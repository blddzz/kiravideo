package io.github.kiravideo.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.kiravideo.KiraVideoApplication;
import io.github.kiravideo.infra.storage.ObjectStorage;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

@Testcontainers(disabledWithoutDocker = true)
class UploadProgressIntegrationTest {

    private static final long PART_SIZE = 8L * 1024 * 1024;
    private static final String REDIS_PASSWORD = "upload-progress-test-password";

    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(
                            "redis:7.4.10-alpine@sha256:e7723ff73d963f5cc6d9c4643ea3d989527a402a319239054e9472a7fb9219a2")
                    .withExposedPorts(6379)
                    .withCommand("redis-server", "--requirepass", REDIS_PASSWORD);

    @Test
    void cachesConfirmedProgressAndRefreshesFromStorageWhenResuming() {
        try (var app =
                new SpringApplication(
                                KiraVideoApplication.class,
                                UploadRecoveryIntegrationTest.StorageStub.class)
                        .run(
                                "--server.port=0",
                                "--spring.profiles.active=api,upload-progress",
                                "--kiravideo.tasks.messaging-enabled=false",
                                "--kiravideo.upload.recovery-enabled=false",
                                "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                                "--spring.datasource.username=" + MYSQL.getUsername(),
                                "--spring.datasource.password=" + MYSQL.getPassword(),
                                "--spring.data.redis.host=" + REDIS.getHost(),
                                "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                                "--spring.data.redis.password=" + REDIS_PASSWORD)) {
            var jdbc = app.getBean(JdbcTemplate.class);
            jdbc.update(
                    "INSERT INTO users (id, username, password_hash) VALUES (1, 'progress_owner', 'test-hash')");
            jdbc.update(
                    "INSERT INTO videos (id, author_id, title, description) VALUES (1, 1, 'upload', '')");
            var storage = app.getBean(ObjectStorage.class);
            when(storage.startUpload(anyString(), anyString(), anyMap()))
                    .thenReturn("storage-session");
            var uploads = app.getBean(UploadSessionService.class);
            var session = uploads.create(1, 1, "progress", 8 * PART_SIZE + 3, "a".repeat(64));
            var first = new ObjectStorage.Part(1, PART_SIZE, "first");
            var invalidLast = new ObjectStorage.Part(9, 2, "invalid-last");
            var last = new ObjectStorage.Part(9, 3, "last");
            var stored = new AtomicReference<>(List.of(first, invalidLast));
            when(storage.parts(session.objectKey(), "storage-session"))
                    .thenAnswer(ignored -> stored.get());

            var firstProgress = new UploadProgress(1, 9, PART_SIZE);
            assertThat(uploads.progress(session.id(), 1, false)).isEqualTo(firstProgress);
            var redis = app.getBean(StringRedisTemplate.class);
            String key = "kiravideo:upload:progress:" + session.objectKey();
            assertThat(redis.opsForValue().getBit(key, 0)).isTrue();
            assertThat(redis.opsForValue().getBit(key, 8)).isFalse();
            assertThat(redis.getExpire(key, TimeUnit.MILLISECONDS)).isBetween(1L, 10_000L);

            // The last PUT arrived at MinIO, but the browser disconnected before the next progress
            // refresh.
            stored.set(List.of(first, last));
            for (int read = 0; read < 10; read++) {
                assertThat(uploads.progress(session.id(), 1, false)).isEqualTo(firstProgress);
            }
            assertThatThrownBy(() -> uploads.progress(session.id(), 2, false))
                    .isInstanceOf(ResponseStatusException.class);
            verify(storage, times(1)).parts(session.objectKey(), "storage-session");

            assertThat(uploads.parts(session.id(), 1)).containsExactly(first, last);
            var resumedProgress = new UploadProgress(2, 9, PART_SIZE + 3);
            assertThat(redis.opsForValue().getBit(key, 8)).isTrue();
            assertThat(uploads.progress(session.id(), 1, false)).isEqualTo(resumedProgress);
            verify(storage, times(2)).parts(session.objectKey(), "storage-session");

            REDIS.stop();
            assertThat(uploads.progress(session.id(), 1, false)).isEqualTo(resumedProgress);
            assertThat(uploads.parts(session.id(), 1)).containsExactly(first, last);
            verify(storage, times(4)).parts(session.objectKey(), "storage-session");
        }
    }
}
