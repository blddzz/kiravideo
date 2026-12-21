package io.github.kiravideo.upload;

import io.github.kiravideo.infra.database.PrimaryReads;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
@Profile("!worker")
class UploadRepository {

    private static final String READ =
            """
            SELECT id, video_id, file_size, sha256, part_size, object_key, storage_upload_id, status,
                   UNIX_TIMESTAMP(expires_at) expiry_epoch, expires_at > CURRENT_TIMESTAMP(6) unexpired
            FROM upload_sessions
            """;
    private static final RowMapper<UploadSession> MAPPER =
            (rs, row) ->
                    new UploadSession(
                            rs.getLong("id"),
                            rs.getLong("video_id"),
                            rs.getLong("file_size"),
                            rs.getString("sha256"),
                            rs.getLong("part_size"),
                            rs.getString("object_key"),
                            rs.getString("storage_upload_id"),
                            UploadSession.Status.valueOf(rs.getString("status")),
                            Instant.ofEpochSecond(rs.getLong("expiry_epoch")),
                            rs.getBoolean("unexpired"));

    private final JdbcClient jdbc;
    private final PrimaryReads reads;

    UploadRepository(JdbcClient jdbc, PrimaryReads reads) {
        this.jdbc = jdbc;
        this.reads = reads;
    }

    Optional<UploadSession> find(long id) {
        return reads.read(
                "upload",
                () -> jdbc.sql(READ + " WHERE id = ?").param(id).query(MAPPER).optional());
    }

    /** Call only after locking the video, in a write transaction: use a current read under MySQL RR. */
    Optional<UploadSession> findForUpdate(long id) {
        return jdbc.sql(READ + " WHERE id = ? FOR UPDATE").param(id).query(MAPPER).optional();
    }

    UploadSession requireSession(long id) {
        return find(id).orElseThrow(UploadRepository::missing);
    }

    UploadSession requireWriteSession(long id) {
        return findForUpdate(id).orElseThrow(UploadRepository::missing);
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "上传会话不存在");
    }

    Optional<UploadSession> findByRequest(long videoId, String requestKey) {
        return jdbc.sql(READ + " WHERE video_id = ? AND request_key = ?")
                .params(videoId, requestKey)
                .query(MAPPER)
                .optional();
    }

    boolean hasActive(long videoId) {
        return jdbc.sql(
                        """
                SELECT EXISTS(SELECT 1 FROM upload_sessions
                    WHERE video_id = ? AND status IN ('INITIALIZING', 'UPLOADING', 'MERGING'))
                """)
                .param(videoId)
                .query(Boolean.class)
                .single();
    }

    long insert(
            long videoId,
            String requestKey,
            long fileSize,
            String sha256,
            String objectKey,
            String token,
            UploadSettings settings) {
        var key = new GeneratedKeyHolder();
        jdbc.sql(
                        """
                INSERT INTO upload_sessions (video_id, request_key, file_size, sha256, part_size, object_key,
                    status, expires_at, operation_token, lease_until)
                VALUES (?, ?, ?, ?, ?, ?, 'INITIALIZING',
                    TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6)), ?,
                    TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6)))
                """)
                .params(
                        videoId,
                        requestKey,
                        fileSize,
                        sha256,
                        settings.partBytes(),
                        objectKey,
                        settings.lifetime().toSeconds(),
                        token,
                        settings.operationLease().toSeconds())
                .update(key, "id");
        return key.getKey().longValue();
    }

    boolean initialized(long id, String token, String storageUploadId) {
        return jdbc.sql(
                                """
                UPDATE upload_sessions SET status = 'UPLOADING', storage_upload_id = ?,
                    operation_token = NULL, lease_until = NULL
                WHERE id = ? AND status = 'INITIALIZING' AND operation_token = ?
                    AND lease_until > CURRENT_TIMESTAMP(6) AND expires_at > CURRENT_TIMESTAMP(6)
                """)
                        .params(storageUploadId, id, token)
                        .update()
                == 1;
    }

    boolean claimInitialization(long id, String token, long leaseSeconds) {
        return jdbc.sql(
                                """
                UPDATE upload_sessions SET operation_token = ?,
                    lease_until = TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE id = ? AND status = 'INITIALIZING' AND expires_at > CURRENT_TIMESTAMP(6)
                    AND (lease_until IS NULL OR lease_until <= CURRENT_TIMESTAMP(6))
                """)
                        .params(token, leaseSeconds, id)
                        .update()
                == 1;
    }

    void deferInitialization(long id, String token, long retrySeconds) {
        jdbc.sql(
                        """
                UPDATE upload_sessions SET operation_token = NULL,
                    lease_until = TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE id = ? AND status = 'INITIALIZING' AND operation_token = ?
                    AND lease_until > CURRENT_TIMESTAMP(6)
                """)
                .params(retrySeconds, id, token)
                .update();
    }

    void renewInitialization(long id, String token, long leaseSeconds) {
        jdbc.sql(
                        """
                UPDATE upload_sessions SET lease_until = TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE id = ? AND status = 'INITIALIZING' AND operation_token = ?
                    AND lease_until > CURRENT_TIMESTAMP(6) AND expires_at > CURRENT_TIMESTAMP(6)
                """)
                .params(leaseSeconds, id, token)
                .update();
    }

    List<UploadSession> recoverableInitializations() {
        return jdbc.sql(
                        READ
                                + """
                WHERE status = 'INITIALIZING' AND expires_at > CURRENT_TIMESTAMP(6)
                    AND (lease_until IS NULL OR lease_until <= CURRENT_TIMESTAMP(6))
                ORDER BY lease_until, id LIMIT 8
                """)
                .query(MAPPER)
                .list();
    }

    boolean claimMerge(long id, String token, long leaseSeconds) {
        return jdbc.sql(
                                """
                UPDATE upload_sessions SET status = 'MERGING', operation_token = ?,
                    lease_until = TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE id = ? AND ((status = 'UPLOADING' AND expires_at > CURRENT_TIMESTAMP(6))
                    OR (status = 'MERGING' AND lease_until <= CURRENT_TIMESTAMP(6)))
                """)
                        .params(token, leaseSeconds, id)
                        .update()
                == 1;
    }

    void queueMerge(long id) {
        jdbc.sql(
                        """
                UPDATE upload_sessions SET status = 'MERGING', operation_token = NULL, lease_until = CURRENT_TIMESTAMP(6)
                WHERE id = ? AND status = 'UPLOADING' AND expires_at > CURRENT_TIMESTAMP(6)
                """)
                .param(id)
                .update();
    }

    boolean finish(
            long id, UploadSession.Status expected, String token, UploadSession.Status next) {
        return jdbc.sql(
                                """
                UPDATE upload_sessions SET status = ?, operation_token = NULL, lease_until = NULL
                WHERE id = ? AND status = ? AND operation_token = ? AND lease_until > CURRENT_TIMESTAMP(6)
                """)
                        .params(next.name(), id, expected.name(), token)
                        .update()
                == 1;
    }

    void renewMerge(long id, String token, long leaseSeconds) {
        jdbc.sql(
                        """
                UPDATE upload_sessions
                SET lease_until = TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE id = ? AND status = 'MERGING' AND operation_token = ?
                    AND lease_until > CURRENT_TIMESTAMP(6)
                """)
                .params(leaseSeconds, id, token)
                .update();
    }

    void expireUnfinished(long videoId) {
        jdbc.sql(
                        """
                UPDATE upload_sessions SET status = 'EXPIRED', operation_token = NULL, lease_until = NULL
                WHERE video_id = ? AND status IN ('INITIALIZING', 'UPLOADING') AND expires_at <= CURRENT_TIMESTAMP(6)
                """)
                .param(videoId)
                .update();
    }

    List<Long> videosWithExpiredUploads() {
        return jdbc.sql(
                        """
                SELECT DISTINCT video_id FROM upload_sessions
                WHERE status IN ('INITIALIZING', 'UPLOADING') AND expires_at <= CURRENT_TIMESTAMP(6)
                LIMIT 20
                """)
                .query(Long.class)
                .list();
    }

    List<UploadSession> recoverableMerges() {
        return jdbc.sql(
                        READ
                                + " WHERE status = 'MERGING' AND lease_until <= CURRENT_TIMESTAMP(6) ORDER BY lease_until, id LIMIT 8")
                .query(MAPPER)
                .list();
    }

    void cancel(long id) {
        jdbc.sql(
                        """
                UPDATE upload_sessions SET status = 'CANCELLED', operation_token = NULL, lease_until = NULL
                WHERE id = ? AND status IN ('INITIALIZING', 'UPLOADING', 'MERGING')
                """)
                .param(id)
                .update();
    }

    void cancelForVideo(long videoId) {
        jdbc.sql(
                        """
                UPDATE upload_sessions SET status = 'CANCELLED', operation_token = NULL, lease_until = NULL
                WHERE video_id = ? AND status IN ('INITIALIZING', 'UPLOADING', 'MERGING')
                """)
                .param(videoId)
                .update();
    }

    List<UploadSession> pendingCleanup() {
        return jdbc.sql(
                        READ
                                + """
                WHERE cleaned_at IS NULL AND (
                    (status IN ('CANCELLED', 'FAILED', 'EXPIRED')
                        AND updated_at <= TIMESTAMPADD(MINUTE, -2, CURRENT_TIMESTAMP(6)))
                    OR (status = 'COMPLETED' AND EXISTS(SELECT 1 FROM videos v
                        WHERE v.id = upload_sessions.video_id
                          AND v.deleted_at <= TIMESTAMPADD(HOUR, -1, CURRENT_TIMESTAMP(6)))))
                ORDER BY updated_at LIMIT 20
                """)
                .query(MAPPER)
                .list();
    }

    void cleaned(long id) {
        jdbc.sql("UPDATE upload_sessions SET cleaned_at = CURRENT_TIMESTAMP(6) WHERE id = ?")
                .param(id)
                .update();
    }
}
