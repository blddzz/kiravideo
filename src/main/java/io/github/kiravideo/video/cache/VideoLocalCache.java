package io.github.kiravideo.video.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import io.github.kiravideo.infra.cache.RedisReadCircuit;
import io.github.kiravideo.video.VideoView;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.time.Duration;

/** Bounded L1. Keys/signatures are validated using the primary, never used as authorization evidence. */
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
                            (Long key, Detail value) ->
                                    256
                                            + 2
                                                    * (value.view().title().length()
                                                            + (value.view().description() == null
                                                                    ? 0
                                                                    : value.view()
                                                                            .description()
                                                                            .length())))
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

    VideoView detail(long id, String signature) {
        var cached = details.getIfPresent(id);
        boolean hit = cached != null && signature.equals(cached.signature());
        meters.counter("kiravideo.video.l1", "kind", "detail", "outcome", hit ? "hit" : "miss")
                .increment();
        return hit ? cached.view() : null;
    }

    void detail(long id, String signature, VideoView view) {
        details.put(id, new Detail(signature, view));
    }

    boolean missing(long id) {
        return missing.getIfPresent(id) != null;
    }

    void missing(long id, boolean value) {
        if (value) {
            missing.put(id, true);
        } else {
            missing.invalidate(id);
        }
    }

    void evict(long id) {
        details.invalidate(id);
        missing.invalidate(id);
    }

    private record Detail(String signature, VideoView view) {}
}
