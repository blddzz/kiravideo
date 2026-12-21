package io.github.kiravideo.task;

import io.github.kiravideo.infra.database.PrimaryReads;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Repository
class TaskRepository {

    private static final String EXECUTION_FIELDS =
            """
            id, video_id, task_type, input_version, delivery_round, execution_id, execution_attempts
            """;
    private static final RowMapper<TaskExecution> EXECUTION =
            (rs, row) ->
                    new TaskExecution(
                            rs.getLong("id"),
                            rs.getLong("video_id"),
                            TaskType.valueOf(rs.getString("task_type")),
                            rs.getLong("input_version"),
                            rs.getInt("delivery_round"),
                            rs.getLong("execution_id"),
                            rs.getInt("execution_attempts"));

    private final JdbcClient jdbc;
    private final PrimaryReads reads;

    TaskRepository(JdbcClient jdbc, PrimaryReads reads) {
        this.jdbc = jdbc;
        this.reads = reads;
    }

    void register(long videoId, TaskType type, long inputVersion) {
        jdbc.sql(
                        """
                INSERT INTO processing_tasks (video_id, task_type, input_version) VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE id = id
                """)
                .params(videoId, type.name(), inputVersion)
                .update();
    }

    int cancel(long videoId) {
        return jdbc.sql(
                        """
                UPDATE processing_tasks SET execution_status = 'CANCELLED', delivery_status = 'CANCELLED',
                    lease_until = NULL, retry_at = NULL, delivery_token = NULL, delivery_available_at = NULL
                WHERE video_id = ? AND execution_status IN ('PENDING', 'RUNNING', 'WAIT_RETRY')
                """)
                .params(videoId)
                .update();
    }

    List<TaskStatus> findStatus(long videoId) {
        return reads.read("task-status", () -> readStatus(videoId));
    }

    private List<TaskStatus> readStatus(long videoId) {
        return jdbc.sql(
                        """
                SELECT id, task_type, execution_status, error_code, execution_attempts
                FROM processing_tasks WHERE video_id = ? ORDER BY id
                """)
                .param(videoId)
                .query(
                        (rs, row) ->
                                new TaskStatus(
                                        rs.getLong("id"),
                                        TaskType.valueOf(rs.getString("task_type")),
                                        TaskExecutionStatus.valueOf(
                                                rs.getString("execution_status")),
                                        rs.getString("error_code"),
                                        rs.getInt("execution_attempts")))
                .list();
    }

    TaskExecution findExecution(long id) {
        return jdbc.sql("SELECT " + EXECUTION_FIELDS + " FROM processing_tasks WHERE id = ?")
                .param(id)
                .query(EXECUTION)
                .optional()
                .orElse(null);
    }

    Map<TaskType, TaskExecutionStatus> currentStates(
            long videoId, Long source, Long track, String readKind) {
        return reads.read(readKind, () -> readCurrentStates(videoId, source, track));
    }

    private Map<TaskType, TaskExecutionStatus> readCurrentStates(
            long videoId, Long source, Long track) {
        return jdbc
                .sql(
                        """
                SELECT task_type, execution_status FROM processing_tasks
                WHERE video_id = ? AND ((task_type IN ('TRANSCODE', 'TRANSCRIBE') AND input_version = ?)
                    OR (task_type IN ('SUMMARIZE', 'INDEX_SUBTITLES') AND input_version = ?))
                """)
                .params(videoId, source == null ? 0L : source, track == null ? 0L : track)
                .query(
                        (row, index) ->
                                Map.entry(
                                        TaskType.valueOf(row.getString("task_type")),
                                        TaskExecutionStatus.valueOf(
                                                row.getString("execution_status"))))
                .list()
                .stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    TaskExecution claim(long id, int deliveryRound, String workerId, long leaseMicros) {
        int updated =
                jdbc.sql(
                                """
                UPDATE processing_tasks SET execution_status = 'RUNNING', execution_attempts = execution_attempts + 1,
                    execution_id = execution_id + 1, worker_id = ?,
                    lease_until = TIMESTAMPADD(MICROSECOND, ?, CURRENT_TIMESTAMP(6)), error_code = NULL,
                    delivery_status = 'DELIVERED', delivery_token = NULL, delivery_available_at = NULL
                WHERE id = ? AND delivery_round = ? AND execution_status = 'PENDING'
                """)
                        .params(workerId, leaseMicros, id, deliveryRound)
                        .update();
        return updated == 1 ? findExecution(id) : null;
    }

    boolean renew(TaskExecution execution, long leaseMicros) {
        return jdbc.sql(
                                """
                UPDATE processing_tasks SET lease_until = TIMESTAMPADD(MICROSECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE id = ? AND execution_id = ? AND execution_status = 'RUNNING'
                    AND lease_until > CURRENT_TIMESTAMP(6)
                """)
                        .params(leaseMicros, execution.taskId(), execution.executionId())
                        .update()
                == 1;
    }

    boolean lockValidExecution(TaskExecution execution) {
        return jdbc.sql(
                        """
                SELECT id FROM processing_tasks WHERE id = ? AND execution_id = ? AND execution_status = 'RUNNING'
                    AND lease_until > CURRENT_TIMESTAMP(6) FOR UPDATE
                """)
                .params(execution.taskId(), execution.executionId())
                .query(Long.class)
                .optional()
                .isPresent();
    }

    boolean isExecutionActive(TaskExecution execution) {
        String versionColumn =
                execution.type().usesSourceUpload()
                        ? "v.source_upload_id"
                        : "v.current_subtitle_track_id";
        return jdbc.sql(
                        """
                SELECT EXISTS(SELECT 1 FROM processing_tasks t JOIN videos v ON v.id = t.video_id
                    WHERE t.id = ? AND t.execution_id = ? AND t.execution_status = 'RUNNING'
                        AND t.lease_until > CURRENT_TIMESTAMP(6) AND v.deleted_at IS NULL
                        AND %s = ?)
                """
                                .formatted(versionColumn))
                .params(execution.taskId(), execution.executionId(), execution.inputVersion())
                .query(Boolean.class)
                .single();
    }

    Set<ProcessingTasks.ExecutionKey> activeExecutions(
            Collection<ProcessingTasks.ExecutionKey> candidates) {
        return activeExecutions(candidates, null);
    }

    LocalDateTime leaseCheckTime() {
        return jdbc.sql("SELECT CURRENT_TIMESTAMP(6)").query(LocalDateTime.class).single();
    }

    Set<ProcessingTasks.ExecutionKey> activeExecutions(
            Collection<ProcessingTasks.ExecutionKey> candidates, LocalDateTime leaseCheckTime) {
        if (candidates == null || candidates.isEmpty()) {
            return Set.of();
        }
        var candidateSet = Set.copyOf(candidates);
        var taskIds =
                candidateSet.stream()
                        .map(ProcessingTasks.ExecutionKey::taskId)
                        .collect(Collectors.toSet());
        return jdbc
                .sql(
                        """
                SELECT id, execution_id FROM processing_tasks
                WHERE id IN (:ids)
                    AND execution_status = 'RUNNING'
                    AND lease_until > COALESCE(:leaseCheckTime, CURRENT_TIMESTAMP(6))
                """)
                .param("ids", taskIds)
                .param("leaseCheckTime", leaseCheckTime, Types.TIMESTAMP)
                .query(
                        (rs, row) ->
                                new ProcessingTasks.ExecutionKey(
                                        rs.getLong("id"), rs.getLong("execution_id")))
                .list()
                .stream()
                .filter(candidateSet::contains)
                .collect(Collectors.toUnmodifiableSet());
    }

    boolean succeed(TaskExecution execution, String resultReference) {
        return jdbc.sql(
                                """
                UPDATE processing_tasks SET execution_status = 'SUCCEEDED', lease_until = NULL, result_ref = ?
                WHERE id = ? AND execution_id = ? AND execution_status = 'RUNNING'
                    AND lease_until > CURRENT_TIMESTAMP(6)
                """)
                        .params(resultReference, execution.taskId(), execution.executionId())
                        .update()
                == 1;
    }

    boolean fail(TaskExecution execution, String errorCode, Long retryMicros) {
        return jdbc.sql(
                                """
                UPDATE processing_tasks SET execution_status = ?, lease_until = NULL, error_code = ?,
                    retry_at = TIMESTAMPADD(MICROSECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE id = ? AND execution_id = ? AND execution_status = 'RUNNING'
                    AND lease_until > CURRENT_TIMESTAMP(6)
                """)
                        .params(
                                failureStatus(retryMicros),
                                errorCode,
                                retryMicros,
                                execution.taskId(),
                                execution.executionId())
                        .update()
                == 1;
    }

    List<TaskExecution> lockExpired() {
        return jdbc.sql(
                        "SELECT "
                                + EXECUTION_FIELDS
                                + """
                FROM processing_tasks
                WHERE execution_status = 'RUNNING' AND lease_until <= CURRENT_TIMESTAMP(6)
                ORDER BY lease_until, id LIMIT 32 FOR UPDATE SKIP LOCKED
                """)
                .query(EXECUTION)
                .list();
    }

    void recoverExpired(TaskExecution execution, Long retryMicros) {
        jdbc.sql(
                        """
                UPDATE processing_tasks SET execution_status = ?, lease_until = NULL, error_code = 'LEASE_EXPIRED',
                    retry_at = TIMESTAMPADD(MICROSECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE id = ? AND execution_id = ? AND execution_status = 'RUNNING'
                    AND lease_until <= CURRENT_TIMESTAMP(6)
                """)
                .params(
                        failureStatus(retryMicros),
                        retryMicros,
                        execution.taskId(),
                        execution.executionId())
                .update();
    }

    List<TaskExecution> lockDueRetries() {
        return jdbc.sql(
                        "SELECT "
                                + EXECUTION_FIELDS
                                + """
                FROM processing_tasks WHERE execution_status = 'WAIT_RETRY' AND retry_at <= CURRENT_TIMESTAMP(6)
                ORDER BY retry_at, id LIMIT 32 FOR UPDATE SKIP LOCKED
                """)
                .query(EXECUTION)
                .list();
    }

    void activateRetry(TaskExecution execution) {
        jdbc.sql(
                        """
                UPDATE processing_tasks SET execution_status = 'PENDING', retry_at = NULL, worker_id = NULL,
                    delivery_round = delivery_round + 1, delivery_status = 'PENDING', delivery_token = NULL,
                    delivery_available_at = CURRENT_TIMESTAMP(6)
                WHERE id = ? AND execution_id = ? AND execution_status = 'WAIT_RETRY'
                """)
                .params(execution.taskId(), execution.executionId())
                .update();
    }

    DeliveryClaim claimDelivery(String token, long claimMicros) {
        var available =
                jdbc.sql(
                                """
                SELECT id, task_type, delivery_round FROM processing_tasks
                WHERE execution_status = 'PENDING' AND delivery_available_at <= CURRENT_TIMESTAMP(6)
                    AND delivery_status IN ('PENDING', 'IN_FLIGHT')
                ORDER BY delivery_available_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                """)
                        .query(
                                (rs, row) ->
                                        new DeliveryClaim(
                                                rs.getLong("id"),
                                                TaskType.valueOf(rs.getString("task_type")),
                                                rs.getInt("delivery_round"),
                                                token))
                        .optional();
        if (available.isEmpty()) {
            return null;
        }
        var claim = available.get();
        jdbc.sql(
                        """
                UPDATE processing_tasks SET delivery_failures = delivery_failures + IF(delivery_status = 'IN_FLIGHT', 1, 0),
                    delivery_attempts = delivery_attempts + 1, delivery_status = 'IN_FLIGHT', delivery_token = ?,
                    delivery_available_at = TIMESTAMPADD(MICROSECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE id = ?
                """)
                .params(token, claimMicros, claim.taskId())
                .update();
        return claim;
    }

    boolean finishDelivery(DeliveryClaim claim, boolean confirmed, long retryMicros) {
        if (confirmed) {
            return jdbc.sql(
                                    """
                    UPDATE processing_tasks SET delivery_status = 'DELIVERED', delivery_token = NULL,
                        delivery_available_at = NULL
                    WHERE id = ? AND delivery_round = ? AND delivery_token = ? AND delivery_status = 'IN_FLIGHT'
                    """)
                            .params(claim.taskId(), claim.deliveryRound(), claim.token())
                            .update()
                    == 1;
        }
        return jdbc.sql(
                                """
                UPDATE processing_tasks SET delivery_status = 'PENDING', delivery_token = NULL,
                    delivery_failures = delivery_failures + 1,
                    delivery_available_at = TIMESTAMPADD(MICROSECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE id = ? AND delivery_round = ? AND delivery_token = ? AND delivery_status = 'IN_FLIGHT'
                """)
                        .params(retryMicros, claim.taskId(), claim.deliveryRound(), claim.token())
                        .update()
                == 1;
    }

    private String failureStatus(Long retryMicros) {
        return retryMicros == null ? "FAILED" : "WAIT_RETRY";
    }

    record DeliveryClaim(long taskId, TaskType type, int deliveryRound, String token) {}
}
