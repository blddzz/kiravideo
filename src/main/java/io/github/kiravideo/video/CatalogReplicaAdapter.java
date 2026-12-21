package io.github.kiravideo.video;

import io.github.kiravideo.infra.database.ReadReplicaJdbc;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.Optional;

/** Executes public catalog queries against the read replica when enabled. */
@Component
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "read-replica", havingValue = "true")
final class CatalogReplicaAdapter implements CatalogReplica {
    private final ReadReplicaJdbc replica;
    private final MeterRegistry meters;

    CatalogReplicaAdapter(ReadReplicaJdbc replica, MeterRegistry meters) {
        this.replica = replica;
        this.meters = meters;
    }

    @Override
    public Optional<CatalogPage> catalog(CatalogQuery query, boolean ai, boolean questions) {
        return replica.query(
                jdbc -> new VideoReadQueries(jdbc).catalog(query, ai, questions),
                () ->
                        meters.counter("kiravideo.video.replica", "outcome", "unavailable")
                                .increment());
    }
}
