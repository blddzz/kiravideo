package io.github.kiravideo.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.kiravideo.infra.storage.ObjectStorage;
import io.github.kiravideo.task.ProcessingTasks.ExecutionKey;
import io.github.kiravideo.task.TaskJdbcFixture;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;

class MediaCleanupTest {
    @Test
    void publicationBetweenCandidateAndLeaseQueriesProtectsHlsPrefix() {
        try (var fixture = new TaskJdbcFixture()) {
            var jdbc = fixture.jdbc;
            jdbc.sql(
                            "CREATE TABLE videos (id BIGINT PRIMARY KEY, hls_prefix VARCHAR(100), deleted_at TIMESTAMP(6))")
                    .update();
            jdbc.sql(
                            """
                    CREATE TABLE media_artifacts (object_prefix VARCHAR(100) PRIMARY KEY,
                        video_id BIGINT, task_id BIGINT, execution_id BIGINT, created_at TIMESTAMP(6))
                    """)
                    .update();
            jdbc.sql("INSERT INTO videos VALUES (7, NULL, NULL)").update();
            jdbc.sql(
                            """
                    INSERT INTO processing_tasks VALUES
                      (1, 7, 'TRANSCODE', 10, 3, 'RUNNING', TIMESTAMPADD(DAY, 1, CURRENT_TIMESTAMP))
                    """)
                    .update();
            jdbc.sql(
                            """
                    INSERT INTO media_artifacts VALUES
                      ('live/', 7, 1, 3, TIMESTAMPADD(DAY, -1, CURRENT_TIMESTAMP)),
                      ('obsolete/', 7, 1, 2, TIMESTAMPADD(DAY, -1, CURRENT_TIMESTAMP))
                    """)
                    .update();

            var publication = new TransactionTemplate(fixture.transactions);
            publication.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            var mapper = mock(MediaArtifactMapper.class);
            var artifacts = spy(new MediaArtifacts(jdbc, mapper));
            doAnswer(
                            call -> {
                                assertThat(
                                                TransactionSynchronizationManager
                                                        .isActualTransactionActive())
                                        .isTrue();
                                assertThat(
                                                TransactionSynchronizationManager
                                                        .isCurrentTransactionReadOnly())
                                        .isTrue();
                                assertThat(
                                                TransactionSynchronizationManager
                                                        .getCurrentTransactionIsolationLevel())
                                        .isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
                                @SuppressWarnings("unchecked")
                                var candidates =
                                        (List<MediaArtifacts.StaleArtifact>) call.callRealMethod();
                                assertThat(candidates)
                                        .extracting(MediaArtifacts.StaleArtifact::prefix)
                                        .containsExactlyInAnyOrder("live/", "obsolete/");
                                // H2 establishes repeatable reads per table. InnoDB establishes a
                                // shared
                                // snapshot when staleCandidates reads the artifact table.
                                var running = new ExecutionKey(1, 3);
                                assertThat(fixture.tasks.activeExecutions(List.of(running)))
                                        .containsExactly(running);
                                publication.executeWithoutResult(
                                        status -> {
                                            jdbc.sql(
                                                            "UPDATE videos SET hls_prefix = 'live/' WHERE id = 7")
                                                    .update();
                                            jdbc.sql(
                                                            "UPDATE processing_tasks SET execution_status = 'SUCCEEDED', lease_until = NULL WHERE id = 1")
                                                    .update();
                                        });
                                return candidates;
                            })
                    .when(artifacts)
                    .staleCandidates(3600);

            var storage = mock(ObjectStorage.class);
            when(storage.keys("obsolete/"))
                    .thenAnswer(
                            call -> {
                                assertThat(
                                                TransactionSynchronizationManager
                                                        .isActualTransactionActive())
                                        .isFalse();
                                return List.of("obsolete/index.m3u8");
                            });
            new MediaCleanup(
                            artifacts,
                            fixture.tasks,
                            storage,
                            new MediaSettings(
                                    "ffmpeg",
                                    "ffprobe",
                                    Duration.ofMinutes(20),
                                    4,
                                    Duration.ofMinutes(15)))
                    .clean();

            assertThat(
                            jdbc.sql("SELECT hls_prefix FROM videos WHERE id = 7")
                                    .query(String.class)
                                    .single())
                    .isEqualTo("live/");
            assertThat(
                            jdbc.sql("SELECT execution_status FROM processing_tasks WHERE id = 1")
                                    .query(String.class)
                                    .single())
                    .isEqualTo("SUCCEEDED");
            verify(storage, never()).keys("live/");
            verify(mapper, never()).deleteById("live/");
            verify(storage).delete("obsolete/index.m3u8");
            verify(mapper).deleteById("obsolete/");
        }
    }
}
