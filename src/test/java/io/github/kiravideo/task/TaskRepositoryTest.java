package io.github.kiravideo.task;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kiravideo.task.ProcessingTasks.ExecutionKey;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

class TaskRepositoryTest {
    @ParameterizedTest
    @EnumSource(
            value = TaskType.class,
            names = {"TRANSCODE", "INDEX_SUBTITLES"})
    void executionRequiresRunningLeaseAnUndeletedVideoAndMatchingInput(TaskType type) {
        try (var fixture = new TaskJdbcFixture()) {
            var jdbc = fixture.jdbc;
            jdbc.sql(
                            """
                    CREATE TABLE videos (
                        id BIGINT PRIMARY KEY, source_upload_id BIGINT,
                        current_subtitle_track_id BIGINT, deleted_at TIMESTAMP(6)
                    )
                    """)
                    .update();
            jdbc.sql("INSERT INTO videos VALUES (7, 11, 22, NULL)").update();
            long input = type.usesSourceUpload() ? 11L : 22L;
            jdbc.sql(
                            """
                    INSERT INTO processing_tasks VALUES (
                        1, 7, ?, ?, 3, 'RUNNING', TIMESTAMPADD(DAY, 1, CURRENT_TIMESTAMP))
                    """)
                    .params(type.name(), input)
                    .update();
            var execution = new TaskExecution(1, 7, type, input, 1, 3, 1);
            var wrongVersion = new TaskExecution(1, 7, type, input + 1, 1, 3, 1);
            var oldExecution = new TaskExecution(1, 7, type, input, 1, 2, 1);

            assertThat(fixture.repository.isExecutionActive(execution)).isTrue();
            assertThat(fixture.repository.isExecutionActive(wrongVersion)).isFalse();
            assertThat(fixture.repository.isExecutionActive(oldExecution)).isFalse();

            jdbc.sql("UPDATE videos SET deleted_at = CURRENT_TIMESTAMP WHERE id = 7").update();
            assertThat(fixture.repository.isExecutionActive(execution)).isFalse();
            jdbc.sql("UPDATE videos SET deleted_at = NULL WHERE id = 7").update();
            jdbc.sql(
                            """
                    UPDATE processing_tasks SET lease_until = TIMESTAMPADD(DAY, -1, CURRENT_TIMESTAMP)
                    WHERE id = 1
                    """)
                    .update();
            assertThat(fixture.repository.isExecutionActive(execution)).isFalse();
        }
    }

    @Test
    void activeExecutionsReturnsOnlyCandidatePairsWithRunningUnexpiredLeases() {
        try (var fixture = new TaskJdbcFixture()) {
            fixture.jdbc
                    .sql(
                            """
                    INSERT INTO processing_tasks VALUES
                      (1, 7, 'TRANSCODE', 11, 3, 'RUNNING', TIMESTAMPADD(DAY, 1, CURRENT_TIMESTAMP)),
                      (2, 7, 'TRANSCRIBE', 11, 5, 'RUNNING', TIMESTAMPADD(DAY, -1, CURRENT_TIMESTAMP)),
                      (3, 7, 'SUMMARIZE', 22, 6, 'SUCCEEDED', NULL),
                      (4, 7, 'INDEX_SUBTITLES', 22, 8, 'RUNNING', TIMESTAMPADD(DAY, 1, CURRENT_TIMESTAMP))
                    """)
                    .update();
            var live = new ExecutionKey(1, 3);
            assertThat(
                            fixture.repository.activeExecutions(
                                    List.of(
                                            live,
                                            live,
                                            new ExecutionKey(1, 2),
                                            new ExecutionKey(2, 5),
                                            new ExecutionKey(3, 6),
                                            new ExecutionKey(4, 7),
                                            new ExecutionKey(5, 1))))
                    .containsExactly(live);
            assertThat(fixture.repository.activeExecutions(List.of())).isEmpty();
        }
    }
}
