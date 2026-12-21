package io.github.kiravideo.video.cache;

import io.github.kiravideo.infra.cache.CoalescedRedisReadCache;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Decoded;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Loaded;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.LocalEntry;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Outcome;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Request;
import io.github.kiravideo.infra.cache.RedisReadCircuit;
import io.github.kiravideo.video.VideoAccess;
import io.github.kiravideo.video.VideoAiReadiness;
import io.github.kiravideo.video.VideoReadQueries;
import io.github.kiravideo.video.VideoReadQueries.Revision;
import io.github.kiravideo.video.VideoView;
import io.github.kiravideo.video.VideoVisibilityChanged;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.function.Supplier;

@Component
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "video-cache", havingValue = "true")
class PublicVideoCache implements PublicVideoDetails {
    private static final String MISSING = "-";
    private static final int MAX_LOCK_ATTEMPTS = 12;

    private final StringRedisTemplate redis;
    private final VideoReadQueries videos;
    private final VideoAccess access;
    private final JsonMapper json;
    private final MeterRegistry meters;
    private final VideoReadLoadGuard guard;
    private final RedisReadCircuit circuit;
    private final VideoLocalCache local;
    private final VideoAiReadiness readiness;
    private final CoalescedRedisReadCache<VideoView> cache;

    PublicVideoCache(
            StringRedisTemplate redis,
            VideoReadQueries videos,
            VideoAccess access,
            JsonMapper json,
            MeterRegistry meters,
            VideoReadLoadGuard guard,
            RedisReadCircuit circuit,
            VideoLocalCache local,
            VideoAiReadiness readiness) {
        this.redis = redis;
        this.videos = videos;
        this.json = json;
        this.meters = meters;
        this.access = access;
        this.guard = guard;
        this.circuit = circuit;
        this.local = local;
        this.readiness = readiness;
        this.cache =
                new CoalescedRedisReadCache<>(
                        redis,
                        circuit,
                        MAX_LOCK_ATTEMPTS,
                        VideoReadLoadGuard::busy,
                        this::recordOutcome);
    }

    @Override
    public VideoView get(long id, Long viewerId, Function<Long, VideoView> loadVisible) {
        if (id < 1) {
            return loadVisible.apply(viewerId);
        }
        if (viewerId == null && local.missing(id)) {
            count("negative");
            throw VideoAccess.notFound();
        }
        var row =
                guard.lookup(
                        () ->
                                videos.detailHint(
                                        id,
                                        viewerId,
                                        readiness.enabled(),
                                        readiness.questionsAvailable()));
        String key = "kiravideo:video:public:" + id;
        if (row == null) {
            access.rememberMissing(id);
            String missingKey = key + ":missing";
            try {
                if (!MISSING.equals(circuit.call(() -> redis.opsForValue().get(missingKey)))) {
                    cache.put(missingKey, MISSING, Duration.ofSeconds(2), () -> {}, false);
                }
            } catch (RedisReadCircuit.Unavailable unavailable) {
                count("fallback");
            }
            local.missing(id, true);
            count("negative");
            throw VideoAccess.notFound();
        }
        if (!row.published()) {
            if (row.draft() != null) {
                return row.draft();
            }
            throw VideoAccess.notFound();
        }
        try {
            return readPublished(id, key, row.revision(), () -> loadVisible.apply(null));
        } catch (ResponseStatusException changed) {
            if (viewerId == null || changed.getStatusCode() != HttpStatus.NOT_FOUND) {
                throw changed;
            }
            // The public hint preceded an unpublish or deletion. Recheck the viewer outside the
            // shared load.
            return guard.load(() -> loadVisible.apply(viewerId));
        }
    }

    private VideoView readPublished(
            long id, String key, Revision hint, Supplier<VideoView> loader) {
        String signature = CatalogSnapshot.videoFingerprint(hint);
        return cache.get(
                new Request<>(
                        key,
                        id + ":" + signature,
                        false,
                        LocalEntry.of(
                                () -> local.detail(id, signature),
                                value -> local.detail(id, signature, value)),
                        raw -> decode(raw, hint),
                        () -> load(id, loader)));
    }

    private Loaded<VideoView> load(long id, Supplier<VideoView> loader) {
        return guard.load(
                () -> {
                    var value = loader.get();
                    String signature = CatalogSnapshot.videoFingerprint(value);
                    return Loaded.cacheable(
                            value,
                            json.writeValueAsString(value),
                            Duration.ofSeconds(ThreadLocalRandom.current().nextInt(8, 13)),
                            () -> {
                                local.missing(id, false);
                                local.detail(id, signature, value);
                            });
                });
    }

    private Decoded<VideoView> decode(String cached, Revision hint) {
        if (MISSING.equals(cached)) {
            return Decoded.miss();
        }
        try {
            var value = json.readValue(cached, VideoView.class);
            return matches(value, hint) ? Decoded.hit(value) : Decoded.miss();
        } catch (JacksonException corrupt) {
            return Decoded.corrupt(false);
        }
    }

    private void recordOutcome(Outcome outcome) {
        switch (outcome) {
            case L1_HIT, L2_HIT -> count("hit");
            case COALESCED -> count("coalesced");
            case SHARED -> count("shared");
            case LOAD -> count("load");
            case CORRUPT -> count("corrupt");
            case FALLBACK, WRITE_UNAVAILABLE -> count("fallback");
            case SUPERSEDED, BUSY -> {}
        }
    }

    private static boolean matches(VideoView value, Revision hint) {
        return value != null
                && value.title() != null
                && value.id() == hint.id()
                && "PUBLISHED".equals(value.status())
                && hint.updatedAt().equals(value.updatedAt())
                && hint.aiReady() == value.aiReady()
                && hint.questionsReady() == value.questionsReady();
    }

    private void count(String outcome) {
        meters.counter("kiravideo.video.public.cache", "outcome", outcome).increment();
    }

    @TransactionalEventListener
    void invalidate(VideoVisibilityChanged changed) {
        // AFTER_COMMIT still runs before JDBC cleanup. Only touch memory here; durable Outbox
        // consumption performs Redis invalidation after the writing transaction has released JDBC.
        local.evict(changed.videoId());
    }

    void evict(long videoId) {
        local.evict(videoId);
        String key = "kiravideo:video:public:" + videoId;
        circuit.call(() -> redis.delete(List.of(key, key + ":missing")));
    }
}
