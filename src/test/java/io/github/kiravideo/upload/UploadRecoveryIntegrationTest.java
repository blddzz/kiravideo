package io.github.kiravideo.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.kiravideo.KiraVideoApplication;
import io.github.kiravideo.infra.storage.ObjectStorage;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Testcontainers(disabledWithoutDocker = true)
class UploadRecoveryIntegrationTest {

    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @Test
    void resumesMissingPartsAndRecoversExactlyOnceAfterTheMergeResponseIsLost() throws Exception {
        var oldDatabase =
                new DriverManagerDataSource(
                        MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(oldDatabase).target("1").load().migrate();
        var oldSchema = new JdbcTemplate(oldDatabase);
        oldSchema.update(
                "INSERT INTO users (id, username, password_hash) VALUES (1, 'upload-owner', 'test-hash')");
        oldSchema.update(
                "INSERT INTO videos (id, author_id, title, description) VALUES (1, 1, 'upload', '')");
        try (var app =
                new SpringApplication(KiraVideoApplication.class, StorageStub.class)
                        .run(
                                "--server.port=0",
                                "--kiravideo.tasks.messaging-enabled=false",
                                "--kiravideo.upload.recovery-enabled=false",
                                "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                                "--spring.datasource.username=" + MYSQL.getUsername(),
                                "--spring.datasource.password=" + MYSQL.getPassword())) {
            var jdbc = app.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("SELECT title FROM videos WHERE id = 1", String.class))
                    .isEqualTo("upload");
            var uploads = app.getBean(UploadSessionService.class);
            var recovery = app.getBean(UploadRecoveryScheduler.class);
            var merges = app.getBean(UploadMergeService.class);
            var storage = app.getBean(ObjectStorage.class);
            byte[] original = {10, 20, 30};
            String hash =
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original));
            when(storage.startUpload(anyString(), anyString(), anyMap()))
                    .thenReturn("storage-session");
            var session = uploads.create(1, 1, "resume-token", original.length, hash);
            assertThat(session.status()).isEqualTo(UploadSession.Status.UPLOADING);
            assertThat(uploads.create(1, 1, "resume-token", original.length, hash).id())
                    .isEqualTo(session.id());
            verify(storage, times(1)).startUpload(anyString(), anyString(), anyMap());

            var parts = List.of(new ObjectStorage.Part(1, original.length, "etag"));
            when(storage.parts(session.objectKey(), "storage-session"))
                    .thenReturn(List.of(), parts);
            var merged = new AtomicBoolean();
            when(storage.stat(session.objectKey()))
                    .thenAnswer(
                            ignored ->
                                    merged.get()
                                            ? Optional.of(
                                                    new ObjectStorage.ObjectInfo(
                                                            original.length,
                                                            Map.of("sha256", hash)))
                                            : Optional.empty());
            when(storage.open(session.objectKey()))
                    .thenAnswer(ignored -> new ByteArrayInputStream(original));

            var incomplete = merges.complete(session.id(), 1);
            assertThat(incomplete.session().status()).isEqualTo(UploadSession.Status.UPLOADING);
            assertThat(incomplete.missingParts()).containsExactly(1);

            var completing = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            doAnswer(
                            ignored -> {
                                completing.countDown();
                                if (!release.await(10, TimeUnit.SECONDS)) {
                                    throw new AssertionError(
                                            "Concurrent completion did not finish");
                                }
                                merged.set(true);
                                throw new IllegalStateException("simulated disconnect after merge");
                            })
                    .when(storage)
                    .completeUpload(session.objectKey(), "storage-session", parts);

            assertThat(merges.queueCompletion(session.id(), 1).session().status())
                    .isEqualTo(UploadSession.Status.MERGING);
            assertThat(merges.queueCompletion(session.id(), 1).session().status())
                    .isEqualTo(UploadSession.Status.MERGING);
            verify(storage, never()).completeUpload(session.objectKey(), "storage-session", parts);

            try (var executor = Executors.newSingleThreadExecutor()) {
                var first = executor.submit(recovery::recover);
                try {
                    assertThat(completing.await(10, TimeUnit.SECONDS)).isTrue();
                    assertThat(merges.complete(session.id(), 1).session().status())
                            .isEqualTo(UploadSession.Status.MERGING);
                    assertThat(
                                    jdbc.queryForObject(
                                            "SELECT COUNT(*) FROM processing_tasks", Long.class))
                            .isZero();
                } finally {
                    release.countDown();
                }
                first.get(10, TimeUnit.SECONDS);
                assertThat(uploads.get(session.id(), 1).status())
                        .isEqualTo(UploadSession.Status.MERGING);
            }

            jdbc.update(
                    "UPDATE upload_sessions SET lease_until = CURRENT_TIMESTAMP(6) WHERE id = ?",
                    session.id());
            recovery.recover();
            assertThat(merges.complete(session.id(), 1).session().status())
                    .isEqualTo(UploadSession.Status.COMPLETED);
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT source_upload_id FROM videos WHERE id = 1", Long.class))
                    .isEqualTo(session.id());
            assertThat(
                            jdbc.queryForList(
                                    "SELECT task_type FROM processing_tasks WHERE input_version = ?",
                                    String.class,
                                    session.id()))
                    .containsExactlyInAnyOrder("TRANSCODE", "TRANSCRIBE");
            verify(storage, times(1)).completeUpload(session.objectKey(), "storage-session", parts);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StorageStub {
        @Bean
        @Primary
        ObjectStorage storageStub() {
            return mock(ObjectStorage.class);
        }
    }
}
