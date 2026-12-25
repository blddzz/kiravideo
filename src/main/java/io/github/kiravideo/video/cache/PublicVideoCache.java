package io.github.kiravideo.video.cache;

import io.github.kiravideo.infra.cache.CoalescedRedisReadCache;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Decoded;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Loaded;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.LocalEntry;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Outcome;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Request;
import io.github.kiravideo.infra.cache.RedisReadCircuit;
import io.github.kiravideo.video.PublicVideoSnapshot;
import io.github.kiravideo.video.VideoCatalogChanged;
import io.github.kiravideo.video.VideoVisibilityChanged;
import io.github.kiravideo.video.cache.VideoLocalCache.Detail;
import io.github.kiravideo.video.cache.VideoLocalCache.DetailRead;
import io.github.kiravideo.video.cache.VideoLocalCache.Uncached;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.util.function.Supplier;

@Component
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "video-cache", havingValue = "true")
class PublicVideoCache implements PublicVideoDetails {
    private static final String PREFIX = "kiravideo:video:public:v3:";
    private static final int MAX_LOCK_ATTEMPTS = 12;

    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final MeterRegistry meters;
    private final VideoReadLoadGuard guard;
    private final RedisReadCircuit circuit;
    private final VideoLocalCache local;
    private final Clock clock;
    private final CoalescedRedisReadCache<DetailRead> cache;

    @Autowired
    PublicVideoCache(
            StringRedisTemplate redis,
            JsonMapper json,
            MeterRegistry meters,
            VideoReadLoadGuard guard,
            RedisReadCircuit circuit,
            VideoLocalCache local) {
        this(redis, json, meters, guard, circuit, local, Clock.systemUTC());
    }

    PublicVideoCache(
            StringRedisTemplate redis,
            JsonMapper json,
            MeterRegistry meters,
            VideoReadLoadGuard guard,
            RedisReadCircuit circuit,
            VideoLocalCache local,
            Clock clock) {
        this.redis = redis;
        this.json = json;
        this.meters = meters;
        this.guard = guard;
        this.circuit = circuit;
        this.local = local;
        this.clock = clock;
        this.cache =
                new CoalescedRedisReadCache<>(
                        redis,
                        circuit,
                        MAX_LOCK_ATTEMPTS,
                        VideoReadLoadGuard::busy,
                        this::recordOutcome);
    }

    @Override
    public Lookup get(long id, boolean guest, Supplier<Lookup> loadPublic) {
        if (id < 1) {
            return Status.BYPASS;
        }
        if (guest && local.missing(id)) {
            return negative();
        }
        String key = PREFIX + id;
        var result =
                cache.get(
                        new Request<>(
                                key,
                                key,
                                false,
                                LocalEntry.of(
                                        () -> local.detail(id, clock.millis()), this::promote),
                                raw -> decode(raw, id),
                                () -> load(id, loadPublic)));
        return switch (result) {
            case Uncached uncached ->
                    uncached.result() == Status.MISSING ? negative() : uncached.result();
            case Detail snapshot ->
                    snapshot.fresh(clock.millis())
                            ? new Published(snapshot.snapshot())
                            : Status.BYPASS;
        };
    }

    private Lookup negative() {
        count("negative");
        return Status.MISSING;
    }

    private void promote(DetailRead read) {
        if (read instanceof Detail snapshot) {
            local.detail(snapshot);
        }
    }

    private Loaded<DetailRead> load(long id, Supplier<Lookup> loader) {
        return guard.load(
                () -> {
                    // Time spent reading the primary also consumes the public snapshot's lifetime.
                    long deadline = clock.millis() + Detail.WINDOW_MILLIS;
                    var result = loader.get();
                    if (result == Status.MISSING) {
                        local.rememberMissing(id);
                    }
                    if (!(result instanceof Published visible)) {
                        return Loaded.superseded(new Uncached(result), () -> {});
                    }
                    var value = visible.snapshot();
                    if (!validPublished(value, id)) {
                        return Loaded.superseded(new Uncached(Status.MISSING), () -> {});
                    }
                    count("load");
                    var snapshot = new Detail(value, deadline);
                    String encoded = json.writeValueAsString(snapshot);
                    long remaining = deadline - clock.millis();
                    if (remaining <= 0) {
                        return Loaded.superseded(snapshot, () -> {});
                    }
                    return Loaded.cacheable(
                            snapshot,
                            encoded,
                            Duration.ofMillis(remaining),
                            () -> local.detail(snapshot));
                });
    }

    private Decoded<DetailRead> decode(String cached, long id) {
        try {
            var snapshot = json.readValue(cached, Detail.class);
            if (snapshot == null || !validPublished(snapshot.snapshot(), id)) {
                return Decoded.corrupt(false);
            }
            return snapshot.fresh(clock.millis()) ? Decoded.hit(snapshot) : Decoded.miss();
        } catch (JacksonException corrupt) {
            return Decoded.corrupt(false);
        }
    }

    private static boolean validPublished(PublicVideoSnapshot value, long id) {
        if (value == null || value.view() == null) {
            return false;
        }
        var view = value.view();
        return view.id() == id
                && view.title() != null
                && "PUBLISHED".equals(view.status())
                && view.hlsReady() == (value.hlsPrefix() != null)
                && view.sourceReady() == (value.sourceUploadId() != null)
                && view.subtitleReady() == "READY".equals(view.subtitleState())
                && view.subtitleReady() == (value.currentSubtitleTrackId() != null)
                && (value.hlsPrefix() == null || !value.hlsPrefix().isBlank())
                && (!value.generatedCoverReady() || value.hlsPrefix() != null);
    }

    private void recordOutcome(Outcome outcome) {
        switch (outcome) {
            case L1_HIT, L2_HIT -> count("hit");
            case COALESCED -> count("coalesced");
            case SHARED -> count("shared");
            case CORRUPT -> count("corrupt");
            case FALLBACK, WRITE_UNAVAILABLE -> count("fallback");
            case LOAD, SUPERSEDED, BUSY -> {}
        }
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

    @TransactionalEventListener
    void invalidate(VideoCatalogChanged changed) {
        local.evict(changed.videoId());
    }

    void evict(long videoId) {
        local.evict(videoId);
        circuit.call(() -> redis.delete(PREFIX + videoId));
    }
}
