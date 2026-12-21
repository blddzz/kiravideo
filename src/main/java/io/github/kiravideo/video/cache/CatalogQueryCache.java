package io.github.kiravideo.video.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import io.github.kiravideo.infra.cache.RedisReadCircuit;
import io.github.kiravideo.video.CatalogPage;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/** Short-lived candidate sets for repeated cursor/search requests, never a source of authorization. */
@Component
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "video-cache", havingValue = "true")
public final class CatalogQueryCache {
    private final Cache<String, AtomicInteger> popularity =
            Caffeine.newBuilder()
                    .maximumSize(1024)
                    .expireAfterAccess(Duration.ofMinutes(5))
                    .build();
    private final Cache<String, Stored> local =
            Caffeine.newBuilder().maximumSize(512).expireAfterWrite(Duration.ofSeconds(2)).build();
    private final StringRedisTemplate redis;
    private final RedisReadCircuit circuit;
    private final JsonMapper json;
    private final MeterRegistry meters;

    CatalogQueryCache(
            StringRedisTemplate redis,
            RedisReadCircuit circuit,
            JsonMapper json,
            MeterRegistry meters) {
        this.redis = redis;
        this.circuit = circuit;
        this.json = json;
        this.meters = meters;
    }

    public String admittedKey(Long before, String keyword, boolean captions) {
        String key =
                "kiravideo:catalog:candidates:v1:"
                        + CatalogSnapshot.hash(before + ":" + captions + ":" + keyword.strip());
        var seen = popularity.get(key, ignored -> new AtomicInteger());
        return seen.updateAndGet(count -> Math.min(2, count + 1)) >= 2 ? key : null;
    }

    public CatalogSnapshot get(String key) {
        var cached = local.getIfPresent(key);
        if (usable(cached)) {
            count("l1-hit");
            return cached.snapshot();
        }
        local.invalidate(key);
        try {
            String raw = circuit.call(() -> redis.opsForValue().get(key));
            if (raw == null || raw.length() > 32768) {
                return null;
            }
            var stored = json.readValue(raw, Stored.class);
            if (!usable(stored)) {
                return null;
            }
            local.put(key, stored);
            count("redis-hit");
            return stored.snapshot();
        } catch (RedisReadCircuit.Unavailable | JacksonException unavailable) {
            return null;
        }
    }

    public void remember(String key, CatalogPage page) {
        var stored = new Stored(CatalogSnapshot.page(page), System.currentTimeMillis() + 2000);
        local.put(key, stored);
        try {
            circuit.call(
                    () -> {
                        redis.opsForValue()
                                .set(key, json.writeValueAsString(stored), Duration.ofSeconds(2));
                        return true;
                    });
        } catch (RedisReadCircuit.Unavailable unavailable) {
            count("fallback");
        }
    }

    public void invalidate(String key) {
        local.invalidate(key);
        try {
            circuit.call(() -> redis.delete(key));
        } catch (RedisReadCircuit.Unavailable unavailable) {
            /* short expiry remains */
        }
    }

    private static boolean usable(Stored value) {
        return value != null
                && value.snapshot() != null
                && value.snapshot().valid()
                && value.expiresAt() > System.currentTimeMillis()
                && value.expiresAt() <= System.currentTimeMillis() + 2500;
    }

    private void count(String outcome) {
        meters.counter("kiravideo.video.catalog.candidates", "outcome", outcome).increment();
    }

    record Stored(CatalogSnapshot snapshot, long expiresAt) {}
}
