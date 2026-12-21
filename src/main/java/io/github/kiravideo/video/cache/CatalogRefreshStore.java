package io.github.kiravideo.video.cache;

import io.github.kiravideo.video.VideoCatalogChanged;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/** One durable, coalescing invalidation intent per video; independent of media execution tasks. */
@Repository
@ConditionalOnProperty(prefix = "kiravideo.features", name = "video-cache", havingValue = "true")
class CatalogRefreshStore {
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;

    CatalogRefreshStore(JdbcClient jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void stage(VideoCatalogChanged changed) {
        jdbc.sql(
                        """
                INSERT INTO catalog_cache_refresh_outbox (video_id) VALUES (?)
                ON DUPLICATE KEY UPDATE revision = revision + 1, pending = TRUE,
                    available_at = CURRENT_TIMESTAMP(6)
                """)
                .param(changed.videoId())
                .update();
    }

    Claim claim() {
        return transactions.execute(
                status -> {
                    var selected =
                            jdbc.sql(
                                            """
                    SELECT video_id, revision FROM catalog_cache_refresh_outbox
                    WHERE pending = TRUE AND available_at <= CURRENT_TIMESTAMP(6)
                      AND (lease_until IS NULL OR lease_until <= CURRENT_TIMESTAMP(6))
                    ORDER BY available_at, video_id LIMIT 1 FOR UPDATE SKIP LOCKED
                    """)
                                    .query(
                                            (row, index) ->
                                                    new Claim(
                                                            row.getLong("video_id"),
                                                            row.getLong("revision"),
                                                            UUID.randomUUID().toString()))
                                    .optional();
                    if (selected.isEmpty()) {
                        return null;
                    }
                    var claim = selected.get();
                    jdbc.sql(
                                    """
                    UPDATE catalog_cache_refresh_outbox
                    SET lease_token = ?, lease_until = TIMESTAMPADD(SECOND, 15, CURRENT_TIMESTAMP(6)),
                        available_at = TIMESTAMPADD(SECOND, 15, CURRENT_TIMESTAMP(6))
                    WHERE video_id = ?
                    """)
                            .params(claim.token(), claim.videoId())
                            .update();
                    return claim;
                });
    }

    boolean finishSend(Claim claim, boolean confirmed) {
        // A broker confirm only starts the consumption deadline. It never clears pending.
        return jdbc.sql(
                                """
                UPDATE catalog_cache_refresh_outbox
                SET lease_token = NULL, lease_until = NULL,
                    available_at = CASE WHEN revision > ? THEN CURRENT_TIMESTAMP(6)
                        ELSE TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6)) END
                WHERE video_id = ? AND lease_token = ? AND lease_until > CURRENT_TIMESTAMP(6)
                """)
                        .params(
                                claim.revision(),
                                confirmed ? 30 : 5,
                                claim.videoId(),
                                claim.token())
                        .update()
                == 1;
    }

    boolean needsApply(long videoId, long revision) {
        return jdbc.sql(
                        """
                SELECT EXISTS(SELECT 1 FROM catalog_cache_refresh_outbox
                    WHERE video_id = ? AND revision >= ? AND applied_revision < ?)
                """)
                .params(videoId, revision, revision)
                .query(Boolean.class)
                .single();
    }

    void applied(long videoId, long revision) {
        jdbc.sql(
                        """
                UPDATE catalog_cache_refresh_outbox
                SET applied_revision = GREATEST(applied_revision, ?),
                    pending = revision > GREATEST(applied_revision, ?)
                WHERE video_id = ? AND revision >= ?
                """)
                .params(revision, revision, videoId, revision)
                .update();
    }

    record Claim(long videoId, long revision, String token) {}
}
