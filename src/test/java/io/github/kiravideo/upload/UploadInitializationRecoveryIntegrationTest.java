package io.github.kiravideo.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.kiravideo.KiraVideoApplication;
import io.github.kiravideo.infra.database.CriticalWrites;
import io.github.kiravideo.infra.storage.ObjectStorage;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

@Testcontainers(disabledWithoutDocker = true)
class UploadInitializationRecoveryIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @Test
    void resumesAfterWritebackRejectionAndNeverAbortsAnUploadAdoptedByANewLeaseOwner()
            throws Exception {
        try (var app =
                        new SpringApplication(KiraVideoApplication.class, StorageFixture.class)
                                .run(
                                        "--server.port=0",
                                        "--kiravideo.tasks.messaging-enabled=false",
                                        "--kiravideo.upload.recovery-enabled=false",
                                        "--kiravideo.media.cleanup-enabled=false",
                                        "--kiravideo.ai.cleanup-enabled=false",
                                        "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                                        "--spring.datasource.username=" + MYSQL.getUsername(),
                                        "--spring.datasource.password=" + MYSQL.getPassword());
                var threads = Executors.newFixedThreadPool(3)) {
            var jdbc = app.getBean(JdbcTemplate.class);
            var uploads = app.getBean(UploadSessionService.class);
            var recovery = app.getBean(UploadRecoveryScheduler.class);
            var writes = app.getBean(CriticalWrites.class);
            var storage = app.getBean(ObjectStorage.class);
            jdbc.update(
                    "INSERT INTO users (id, username, password_hash) VALUES (1, 'init_owner', 'unused')");
            jdbc.update(
                    """
                    INSERT INTO videos (id, author_id, title, description)
                    VALUES (101, 1, 'retry', ''), (102, 1, 'background', ''), (103, 1, 'fenced', ''), (104, 1, 'expiry', '')
                    """);
            var pending = new ConcurrentHashMap<String, List<String>>();
            var afterCreate = new AtomicReference<Consumer<String>>(key -> {});
            when(storage.pendingUploads(anyString()))
                    .thenAnswer(call -> pending.getOrDefault(call.getArgument(0), List.of()));
            when(storage.startUpload(anyString(), anyString(), anyMap()))
                    .thenAnswer(
                            call -> {
                                assertThat(
                                                TransactionSynchronizationManager
                                                        .isActualTransactionActive())
                                        .isFalse();
                                String key = call.getArgument(0);
                                pending.put(key, List.of("minio-" + key));
                                afterCreate.get().accept(key);
                                return "minio-" + key;
                            });

            for (long videoId : new long[] {101, 102}) {
                var entered = new CountDownLatch(2);
                var release = new CountDownLatch(1);
                var holders = new java.util.ArrayList<Future<?>>();
                afterCreate.set(
                        key -> {
                            for (int i = 0; i < 2; i++) {
                                holders.add(
                                        threads.submit(
                                                () ->
                                                        writes.execute(
                                                                "fixture",
                                                                () -> {
                                                                    entered.countDown();
                                                                    waitFor(release);
                                                                    return null;
                                                                })));
                            }
                            waitFor(entered);
                        });
                UploadSession initial;
                try {
                    initial = uploads.create(videoId, 1, "same-request", 3, "a".repeat(64));
                    assertThat(initial.status()).isEqualTo(UploadSession.Status.INITIALIZING);
                    assertThat(
                                    jdbc.queryForObject(
                                            "SELECT storage_upload_id FROM upload_sessions WHERE id = ?",
                                            String.class,
                                            initial.id()))
                            .isNull();
                } finally {
                    release.countDown();
                }
                for (var holder : holders) {
                    holder.get(5, TimeUnit.SECONDS);
                }
                afterCreate.set(key -> {});
                jdbc.update(
                        "UPDATE upload_sessions SET lease_until = CURRENT_TIMESTAMP(6) - INTERVAL 1 SECOND WHERE id = ?",
                        initial.id());
                UploadSession resumed;
                if (videoId == 101) {
                    resumed = uploads.create(videoId, 1, "same-request", 3, "a".repeat(64));
                } else {
                    recovery.recover();
                    resumed = uploads.get(initial.id(), 1);
                }
                assertThat(resumed.id()).isEqualTo(initial.id());
                assertThat(resumed.objectKey()).isEqualTo(initial.objectKey());
                assertThat(resumed.status()).isEqualTo(UploadSession.Status.UPLOADING);
                assertThat(resumed.storageUploadId()).isEqualTo("minio-" + initial.objectKey());
                verify(storage, times(1))
                        .startUpload(
                                org.mockito.ArgumentMatchers.eq(initial.objectKey()),
                                anyString(),
                                anyMap());
            }

            var started = new CountDownLatch(1);
            var finishOld = new CountDownLatch(1);
            afterCreate.set(
                    key -> {
                        started.countDown();
                        waitFor(finishOld);
                    });
            var old = threads.submit(() -> uploads.create(103, 1, "fence", 3, "b".repeat(64)));
            UploadSession adopted;
            try {
                waitFor(started);
                jdbc.update(
                        "UPDATE upload_sessions SET lease_until = CURRENT_TIMESTAMP(6) - INTERVAL 1 SECOND WHERE video_id = 103");
                adopted = uploads.create(103, 1, "fence", 3, "b".repeat(64));
                assertThat(adopted.status()).isEqualTo(UploadSession.Status.UPLOADING);
            } finally {
                finishOld.countDown();
            }
            assertThat(old.get(5, TimeUnit.SECONDS).storageUploadId())
                    .isEqualTo(adopted.storageUploadId());
            verify(storage, never()).abortUpload(adopted.objectKey(), adopted.storageUploadId());

            // An uncertain Create response stays recoverable, but the overall session lifetime
            // still wins.
            afterCreate.set(
                    key -> {
                        throw new IllegalStateException("response lost after MinIO creation");
                    });
            var expiring = uploads.create(104, 1, "expiry", 3, "c".repeat(64));
            assertThat(expiring.status()).isEqualTo(UploadSession.Status.INITIALIZING);
            jdbc.update(
                    "UPDATE upload_sessions SET expires_at = CURRENT_TIMESTAMP(6) - INTERVAL 1 SECOND WHERE id = ?",
                    expiring.id());
            recovery.recover();
            assertThat(uploads.get(expiring.id(), 1).status())
                    .isEqualTo(UploadSession.Status.EXPIRED);
        }
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) {
                throw new AssertionError("fixture wait expired");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StorageFixture {
        @Bean
        @Primary
        ObjectStorage storageFixture() {
            return mock(ObjectStorage.class);
        }
    }
}
