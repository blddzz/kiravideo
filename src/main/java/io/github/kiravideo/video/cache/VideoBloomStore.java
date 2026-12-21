package io.github.kiravideo.video.cache;

import io.github.kiravideo.infra.database.CriticalWrites;
import io.github.kiravideo.infra.database.PrimaryReads;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

/** Coordinates the ID boundary; never calls Redis while owning the creation barrier. */
@Repository
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "video-bloom", havingValue = "true")
public class VideoBloomStore {
    private final JdbcClient jdbc;
    private final CriticalWrites writes;
    private final PrimaryReads reads;

    VideoBloomStore(JdbcClient jdbc, CriticalWrites writes, PrimaryReads reads) {
        this.jdbc = jdbc;
        this.writes = writes;
        this.reads = reads;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void fenceCreation() {
        jdbc.sql("SELECT id FROM video_bloom_control WHERE id = 1 FOR SHARE")
                .query(Integer.class)
                .single();
    }

    String namespace() {
        return reads.read(
                "bloom-control",
                () ->
                        jdbc.sql("SELECT namespace FROM video_bloom_control WHERE id = 1")
                                .query(String.class)
                                .single());
    }

    Seal seal() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Bloom sealing requires its own fresh transaction");
        }
        return writes.transaction(
                "bloom-seal",
                () -> {
                    String namespace =
                            jdbc.sql(
                                            "SELECT namespace FROM video_bloom_control WHERE id = 1 FOR UPDATE")
                                    .query(String.class)
                                    .single();
                    long upper =
                            jdbc.sql("SELECT COALESCE(MAX(id), 0) FROM videos")
                                    .query(Long.class)
                                    .single();
                    return new Seal(namespace, upper);
                });
    }

    List<Long> ids(long after, long upper, int limit) {
        return reads.read(
                "bloom-build",
                () ->
                        jdbc.sql(
                                        "SELECT id FROM videos WHERE id > ? AND id <= ? ORDER BY id LIMIT ?")
                                .params(after, upper, limit)
                                .query(Long.class)
                                .list());
    }

    record Seal(String namespace, long upper) {}
}
