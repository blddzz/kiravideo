package io.github.kiravideo.video.cache;

import io.github.kiravideo.video.CatalogPage;
import io.github.kiravideo.video.CatalogQuery;
import io.github.kiravideo.video.CatalogReplica;
import io.github.kiravideo.video.VideoAiReadiness;
import io.github.kiravideo.video.VideoReadQueries;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import java.util.List;

@Component
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "video-cache", havingValue = "true")
final class CachedCatalogResponses implements CatalogResponses {
    private static final CatalogPage EMPTY_PAGE = new CatalogPage(List.of(), null);

    private final VideoReadQueries queries;
    private final CatalogCache cache;
    private final CatalogQueryCache candidates;
    private final VideoReadLoadGuard guard;
    private final CatalogReplica replica;
    private final VideoAiReadiness readiness;
    private final JsonMapper json;
    private final MeterRegistry meters;

    CachedCatalogResponses(
            VideoReadQueries queries,
            CatalogCache cache,
            CatalogQueryCache candidates,
            VideoReadLoadGuard guard,
            CatalogReplica replica,
            VideoAiReadiness readiness,
            JsonMapper json,
            MeterRegistry meters) {
        this.queries = queries;
        this.cache = cache;
        this.candidates = candidates;
        this.guard = guard;
        this.replica = replica;
        this.readiness = readiness;
        this.json = json;
        this.meters = meters;
    }

    @Override
    public byte[] response(CatalogQuery query, boolean paged) {
        if (query.before() == null && query.keyword().isEmpty()) {
            return homepage(query, paged, false);
        }
        boolean ai = readiness.enabled();
        boolean questions = readiness.questionsAvailable();
        String key = candidates.admittedKey(query.before(), query.keyword(), query.captionsOnly());
        if (key != null) {
            var saved = candidates.get(key);
            if (saved != null) {
                if (saved.entries().isEmpty()) {
                    return cache.get(saved, paged, () -> EMPTY_PAGE, false);
                }
                var ids = saved.entries().stream().map(CatalogSnapshot.Entry::id).toList();
                var checked =
                        guard.lookup(
                                query.keyword(),
                                () -> queries.catalogHints(query, ids, ai, questions));
                var current =
                        new CatalogSnapshot(CatalogSnapshot.hints(checked).entries(), saved.more());
                if (current.equals(saved)) {
                    return cache.get(
                            current,
                            paged,
                            () -> loadSnapshot(current, query, ai, questions),
                            false);
                }
                candidates.invalidate(key);
            }
        }
        var page = loadPrimary(query, ai, questions);
        if (key != null) {
            candidates.remember(key, page);
            return cache.remember(page, paged);
        }
        return json.writeValueAsBytes(paged ? page : page.items());
    }

    void prewarm() {
        homepage(new CatalogQuery(null, "", false), true, true);
        homepage(new CatalogQuery(null, "", true), true, true);
    }

    private byte[] homepage(CatalogQuery query, boolean paged, boolean requireRedis) {
        boolean ai = readiness.enabled();
        boolean questions = readiness.questionsAvailable();
        var hints = guard.lookup(() -> queries.catalogHints(query, List.of(), ai, questions));
        var snapshot = CatalogSnapshot.hints(hints);
        return cache.get(
                snapshot,
                paged,
                () ->
                        snapshot.entries().isEmpty()
                                ? EMPTY_PAGE
                                : loadSnapshot(snapshot, query, ai, questions),
                requireRedis);
    }

    private CatalogPage loadSnapshot(
            CatalogSnapshot expected, CatalogQuery query, boolean ai, boolean questions) {
        if (!query.keyword().isEmpty()) {
            return loadPrimary(query, ai, questions);
        }
        return guard.load(
                () -> {
                    var replicaPage = replica.catalog(query, ai, questions);
                    if (replicaPage.isPresent()) {
                        var page = replicaPage.get();
                        boolean current = expected.equals(CatalogSnapshot.page(page));
                        meters.counter(
                                        "kiravideo.video.replica",
                                        "outcome",
                                        current ? "used" : "lag-fallback")
                                .increment();
                        if (current) {
                            return page;
                        }
                    }
                    return loadPrimary(query, ai, questions);
                });
    }

    private CatalogPage loadPrimary(CatalogQuery query, boolean ai, boolean questions) {
        return guard.catalogLoad(query.keyword(), () -> queries.catalog(query, ai, questions));
    }
}
