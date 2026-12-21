package io.github.kiravideo.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.kiravideo.KiraVideoApplication;
import io.github.kiravideo.infra.database.PrimaryReadBudget;
import io.github.kiravideo.infra.storage.ObjectStorage;
import io.micrometer.core.instrument.MeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Testcontainers(disabledWithoutDocker = true)
class UploadWriteAdmissionIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @Test
    void fullOrdinaryReadBudgetDoesNotRejectCreateOrEitherCompletionPath() throws Exception {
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
                var threads = Executors.newFixedThreadPool(6)) {
            var jdbc = app.getBean(JdbcTemplate.class);
            jdbc.update(
                    "INSERT INTO users (id, username, password_hash) VALUES (1, 'admission_owner', 'unused')");
            jdbc.update(
                    """
                    INSERT INTO videos (id, author_id, title, description)
                    VALUES (101, 1, 'async', ''), (102, 1, 'sync', '')
                    """);
            var uploads = app.getBean(UploadSessionService.class);
            var merges = app.getBean(UploadMergeService.class);
            var budget = app.getBean(PrimaryReadBudget.class);
            var storage = app.getBean(ObjectStorage.class);
            var meters = app.getBean(MeterRegistry.class);
            when(storage.startUpload(anyString(), anyString(), anyMap()))
                    .thenAnswer(
                            ignored -> {
                                assertThat(
                                                TransactionSynchronizationManager
                                                        .isActualTransactionActive())
                                        .isFalse();
                                assertThat(
                                                meters.get("kiravideo.database.critical.active")
                                                        .gauge()
                                                        .value())
                                        .isZero();
                                return "storage-session";
                            });
            var entered = new CountDownLatch(6);
            var release = new CountDownLatch(1);
            for (int i = 0; i < 6; i++) {
                threads.submit(
                        () ->
                                budget.read(
                                        "fixture",
                                        () -> {
                                            entered.countDown();
                                            try {
                                                if (!release.await(30, TimeUnit.SECONDS)) {
                                                    throw new AssertionError(
                                                            "fixture wait expired");
                                                }
                                            } catch (InterruptedException interrupted) {
                                                Thread.currentThread().interrupt();
                                            }
                                            return null;
                                        }));
            }
            try {
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> uploads.get(1, 1))
                        .isInstanceOf(PrimaryReadBudget.Overloaded.class);
                String hash = "a".repeat(64);
                var async = uploads.create(101, 1, "async", 3, hash);
                assertThat(async.status()).isEqualTo(UploadSession.Status.UPLOADING);
                assertThat(uploads.create(101, 1, "async", 3, hash).id()).isEqualTo(async.id());
                assertThat(merges.queueCompletion(async.id(), 1).session().status())
                        .isEqualTo(UploadSession.Status.MERGING);
                assertThat(merges.queueCompletion(async.id(), 1).session().status())
                        .isEqualTo(UploadSession.Status.MERGING);
                assertThatThrownBy(() -> merges.queueCompletion(async.id(), 2))
                        .isInstanceOfSatisfying(
                                ResponseStatusException.class,
                                error -> assertThat(error.getStatusCode().value()).isEqualTo(404));

                var sync = uploads.create(102, 1, "sync", 3, hash);
                when(storage.parts(sync.objectKey(), "storage-session"))
                        .thenAnswer(
                                ignored -> {
                                    assertThat(
                                                    TransactionSynchronizationManager
                                                            .isActualTransactionActive())
                                            .isFalse();
                                    assertThat(
                                                    meters.get("kiravideo.database.critical.active")
                                                            .gauge()
                                                            .value())
                                            .isZero();
                                    return List.of();
                                });
                var missing = merges.complete(sync.id(), 1);
                assertThat(missing.session().status()).isEqualTo(UploadSession.Status.UPLOADING);
                assertThat(missing.missingParts()).containsExactly(1);
            } finally {
                release.countDown();
            }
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
