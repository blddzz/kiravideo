package io.github.kiravideo.video.cache;

import io.github.kiravideo.infra.cache.CoalescedRedisReadCache;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Decoded;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Loaded;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.LocalEntry;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Outcome;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Request;
import io.github.kiravideo.infra.cache.RedisReadCircuit;
import io.github.kiravideo.video.CatalogPage;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import java.util.zip.CRC32;

@Component
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "video-cache", havingValue = "true")
public final class CatalogCache {
    private static final int MAX_LOCK_ATTEMPTS = 8;

    private final JsonMapper json;
    private final VideoLocalCache local;
    private final MeterRegistry meters;
    private final CoalescedRedisReadCache<byte[]> cache;

    CatalogCache(
            StringRedisTemplate redis,
            JsonMapper json,
            RedisReadCircuit circuit,
            VideoLocalCache local,
            MeterRegistry meters) {
        this.json = json;
        this.local = local;
        this.meters = meters;
        this.cache =
                new CoalescedRedisReadCache<>(
                        redis,
                        circuit,
                        MAX_LOCK_ATTEMPTS,
                        VideoReadLoadGuard::busy,
                        this::recordOutcome);
    }

    public byte[] get(
            CatalogSnapshot snapshot,
            boolean paged,
            Supplier<CatalogPage> loader,
            boolean requireRedis) {
        count("lookup");
        String key = key(snapshot, paged);
        return cache.get(
                new Request<>(
                        key,
                        key,
                        requireRedis,
                        LocalEntry.of(() -> local.body(key), body -> local.body(key, body)),
                        raw -> decode(raw, paged),
                        () -> load(key, snapshot, paged, loader)));
    }

    public byte[] remember(CatalogPage page, boolean paged) {
        byte[] body = serialize(page, paged);
        String key = key(CatalogSnapshot.page(page), paged);
        cache.put(key, encode(body), ttl(page), () -> local.body(key, body), false);
        return body;
    }

    private Loaded<byte[]> load(
            String key, CatalogSnapshot snapshot, boolean paged, Supplier<CatalogPage> loader) {
        var page = loader.get();
        byte[] body = serialize(page, paged);
        var loadedSnapshot = CatalogSnapshot.page(page);
        if (snapshot.equals(loadedSnapshot)) {
            return Loaded.cacheable(body, encode(body), ttl(page), () -> local.body(key, body));
        }
        String loadedKey = key(loadedSnapshot, paged);
        return Loaded.superseded(body, () -> local.body(loadedKey, body));
    }

    private Decoded<byte[]> decode(String value, boolean paged) {
        int separator = value.indexOf('\n');
        if (value.length() > 1024 * 1024 || separator < 1 || separator > 16) {
            return Decoded.corrupt(true);
        }
        String payload = value.substring(separator + 1);
        var body = payload.getBytes(StandardCharsets.UTF_8);
        if (!payload.startsWith(paged ? "{" : "[")
                || !value.substring(0, separator).equals(checksum(body))) {
            return Decoded.corrupt(true);
        }
        return Decoded.hit(body);
    }

    private void recordOutcome(Outcome outcome) {
        switch (outcome) {
            case L1_HIT, L2_HIT -> count("hit");
            case COALESCED -> count("coalesced");
            case SHARED -> count("shared");
            case LOAD -> count("load");
            case CORRUPT -> count("corrupt");
            case SUPERSEDED -> count("superseded");
            case BUSY -> count("busy");
            case FALLBACK -> count("fallback");
            case WRITE_UNAVAILABLE -> count("write-unavailable");
        }
    }

    private static String encode(byte[] body) {
        return checksum(body) + "\n" + new String(body, StandardCharsets.UTF_8);
    }

    private static Duration ttl(CatalogPage page) {
        return Duration.ofSeconds(
                page.items().isEmpty() ? 2 : ThreadLocalRandom.current().nextInt(8, 13));
    }

    private static String key(CatalogSnapshot snapshot, boolean paged) {
        return "kiravideo:catalog:v3:" + (paged ? "page:" : "items:") + snapshot.fingerprint();
    }

    private static String checksum(byte[] body) {
        var crc = new CRC32();
        crc.update(body);
        return Long.toHexString(crc.getValue());
    }

    private byte[] serialize(CatalogPage page, boolean paged) {
        return json.writeValueAsBytes(paged ? page : page.items());
    }

    private void count(String outcome) {
        meters.counter("kiravideo.video.catalog.cache", "outcome", outcome).increment();
    }
}
