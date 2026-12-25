package io.github.kiravideo.video.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import io.github.kiravideo.infra.cache.RedisReadCircuit;
import io.github.kiravideo.video.PublicVideoSnapshot;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.time.Duration;

/** Bounded L1. Public snapshots never grant access to content. */
@Configuration(proxyBeanMethods = false)
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "video-cache", havingValue = "true")
class VideoLocalCache {
    private final Cache<String, byte[]> bodies =
            Caffeine.newBuilder()
                    .maximumWeight(16 * 1024 * 1024)
                    .expireAfterWrite(Duration.ofSeconds(2))
                    .weigher((String key, byte[] value) -> value.length)
                    .build();
    private final Cache<Long, Detail> details =
            Caffeine.newBuilder()
                    .maximumWeight(8 * 1024 * 1024)
                    .expireAfterWrite(Duration.ofSeconds(2))
                    .weigher(
                            (Long key, Detail value) -> {
                                var snapshot = value.snapshot();
                                var view = snapshot.view();
                                return 320
                                        + 2
                                                * (view.title().length()
                                                        + length(view.description())
                                                        + length(snapshot.hlsPrefix()));
                            })
                    .build();
    private final MeterRegistry meters;
    private final Cache<Long, Boolean> missing =
            Caffeine.newBuilder().maximumSize(4096).expireAfterWrite(Duration.ofSeconds(1)).build();

    VideoLocalCache(MeterRegistry meters) {
        this.meters = meters;
    }

    @Bean
    RedisReadCircuit videoRedisReadCircuit(MeterRegistry meters) {
        return new RedisReadCircuit(meters, "kiravideo.video.redis.circuit");
    }

    byte[] body(String key) {
        var value = bodies.getIfPresent(key);
        meters.counter(
                        "kiravideo.video.l1",
                        "kind",
                        "catalog",
                        "outcome",
                        value == null ? "miss" : "hit")
                .increment();
        return value;
    }

    void body(String key, byte[] body) {
        bodies.put(key, body);
    }

    Detail detail(long id, long now) {
        var cached = details.getIfPresent(id);
        boolean hit = cached != null && cached.fresh(now);
        meters.counter("kiravideo.video.l1", "kind", "detail", "outcome", hit ? "hit" : "miss")
                .increment();
        return hit ? cached : null;
    }

    void detail(Detail value) {
        long id = value.snapshot().view().id();
        missing.invalidate(id);
        details.put(id, value);
    }

    private static int length(String value) {
        return value == null ? 0 : value.length();
    }

    boolean missing(long id) {
        return missing.getIfPresent(id) != null;
    }

    void rememberMissing(long id) {
        missing.put(id, true);
    }

    void evict(long id) {
        details.invalidate(id);
        missing.invalidate(id);
    }

    sealed interface DetailRead {}

    record Uncached(PublicVideoDetails.Lookup result) implements DetailRead {}

    record Detail(PublicVideoSnapshot snapshot, long expiresAtMillis) implements DetailRead {
        static final long WINDOW_MILLIS = 5000;

        boolean fresh(long now) {
            return expiresAtMillis > now && expiresAtMillis <= now + WINDOW_MILLIS;
        }
    }
}
