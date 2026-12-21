package io.github.kiravideo.media;

import io.github.kiravideo.task.ProcessingTasks.ExecutionKey;
import io.github.kiravideo.task.TaskExecution;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
@Profile("worker")
class MediaArtifacts {

    private final JdbcClient jdbc;
    private final MediaArtifactMapper artifacts;

    MediaArtifacts(JdbcClient jdbc, MediaArtifactMapper artifacts) {
        this.jdbc = jdbc;
        this.artifacts = artifacts;
    }

    void track(TaskExecution execution, String prefix) {
        var artifact = new MediaArtifactRow();
        artifact.taskId = execution.taskId();
        artifact.executionId = execution.executionId();
        artifact.videoId = execution.videoId();
        artifact.objectPrefix = prefix;
        artifacts.insert(artifact);
    }

    List<StaleArtifact> staleCandidates(long retentionSeconds) {
        return jdbc.sql(
                        """
                SELECT a.object_prefix, a.task_id, a.execution_id
                FROM media_artifacts a
                JOIN videos v ON v.id = a.video_id
                WHERE a.created_at <= TIMESTAMPADD(SECOND, -?, CURRENT_TIMESTAMP(6))
                    AND (v.hls_prefix IS NULL OR v.hls_prefix <> a.object_prefix
                         OR v.deleted_at <= TIMESTAMPADD(SECOND, -?, CURRENT_TIMESTAMP(6)))
                ORDER BY a.created_at LIMIT 20
                """)
                .params(retentionSeconds, retentionSeconds)
                .query(
                        (row, index) ->
                                new StaleArtifact(
                                        row.getString("object_prefix"),
                                        new ExecutionKey(
                                                row.getLong("task_id"),
                                                row.getLong("execution_id"))))
                .list();
    }

    void discard(String prefix) {
        artifacts.deleteById(prefix);
    }

    record StaleArtifact(String prefix, ExecutionKey execution) {}
}
