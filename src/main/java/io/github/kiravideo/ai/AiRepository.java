package io.github.kiravideo.ai;

import io.github.kiravideo.infra.database.PrimaryReads;
import io.github.kiravideo.task.ProcessingTasks.ExecutionKey;
import io.github.kiravideo.task.TaskExecution;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

@Repository
class AiRepository {
    private final JdbcClient jdbc;
    private final SubtitleIndexAttemptMapper attempts;
    private final PrimaryReads reads;

    AiRepository(JdbcClient jdbc, SubtitleIndexAttemptMapper attempts, PrimaryReads reads) {
        this.jdbc = jdbc;
        this.attempts = attempts;
        this.reads = reads;
    }

    List<TrackReadiness> trackReadiness(Collection<Long> trackIds) {
        return reads.read(
                "ai-metadata",
                () ->
                        jdbc.sql(
                                        """
                SELECT t.id, t.index_version, s.track_id IS NOT NULL AS has_summary
                FROM video_subtitle_tracks t
                LEFT JOIN video_ai_summary s ON s.track_id = t.id
                WHERE t.id IN (:ids)
                """)
                                .param("ids", trackIds)
                                .query(
                                        (row, index) ->
                                                new TrackReadiness(
                                                        row.getLong("id"),
                                                        row.getString("index_version"),
                                                        row.getBoolean("has_summary")))
                                .list());
    }

    record TrackReadiness(long id, String version, boolean hasSummary) {}

    void trackIndex(TaskExecution execution, String version) {
        var attempt = new SubtitleIndexAttemptRow();
        attempt.version = version;
        attempt.videoId = execution.videoId();
        attempt.trackId = execution.inputVersion();
        attempt.taskId = execution.taskId();
        attempt.executionId = execution.executionId();
        attempts.insert(attempt);
    }

    List<IndexAttempt> staleIndexes() {
        return jdbc.sql(
                        """
                SELECT a.version, a.video_id, a.task_id, a.execution_id
                FROM video_subtitle_index_attempts a
                JOIN videos v ON v.id = a.video_id
                JOIN video_subtitle_tracks s ON s.id = a.track_id
                WHERE a.created_at <= TIMESTAMPADD(HOUR, -1, CURRENT_TIMESTAMP(6))
                  AND (v.deleted_at IS NOT NULL OR NOT (v.current_subtitle_track_id <=> a.track_id)
                       OR NOT (s.index_version <=> a.version))
                ORDER BY a.created_at LIMIT 20
                """)
                .query(
                        (row, index) ->
                                new IndexAttempt(
                                        row.getString("version"),
                                        row.getLong("video_id"),
                                        new ExecutionKey(
                                                row.getLong("task_id"),
                                                row.getLong("execution_id"))))
                .list();
    }

    void forgetIndex(String version) {
        attempts.deleteById(version);
    }

    @Transactional
    public boolean consumeQuestion(long userId, int hourlyLimit) {
        jdbc.sql(
                        """
                INSERT INTO video_question_quota (user_id, window_hour, used_count)
                VALUES (?, FLOOR(UNIX_TIMESTAMP() / 3600), 0)
                ON DUPLICATE KEY UPDATE user_id = user_id
                """)
                .param(userId)
                .update();
        return jdbc.sql(
                                """
                UPDATE video_question_quota
                SET used_count = IF(window_hour = FLOOR(UNIX_TIMESTAMP() / 3600), used_count + 1, 1),
                    window_hour = FLOOR(UNIX_TIMESTAMP() / 3600)
                WHERE user_id = ? AND (window_hour <> FLOOR(UNIX_TIMESTAMP() / 3600) OR used_count < ?)
                """)
                        .params(userId, hourlyLimit)
                        .update()
                == 1;
    }

    record IndexAttempt(String version, long videoId, ExecutionKey execution) {}
}
