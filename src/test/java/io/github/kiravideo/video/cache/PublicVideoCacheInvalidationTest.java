package io.github.kiravideo.video.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.kiravideo.infra.cache.RedisReadCircuit;
import io.github.kiravideo.infra.database.PrimaryReadBudget;
import io.github.kiravideo.video.CatalogPage;
import io.github.kiravideo.video.PublicVideoSnapshot;
import io.github.kiravideo.video.VideoCatalogChanged;
import io.github.kiravideo.video.VideoReadQueries;
import io.github.kiravideo.video.VideoView;
import io.github.kiravideo.video.VideoVisibilityChanged;
import io.github.kiravideo.video.cache.PublicVideoDetails.Draft;
import io.github.kiravideo.video.cache.PublicVideoDetails.Published;
import io.github.kiravideo.video.cache.PublicVideoDetails.Status;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

class PublicVideoCacheInvalidationTest {
    private static final String KEY = "kiravideo:video:public:v3:42";
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final Clock clock = mock(Clock.class);
    private final VideoLocalCache local = new VideoLocalCache(meters);
    private final JsonMapper json = JsonMapper.builder().build();

    private PublicVideoCache details() {
        return new PublicVideoCache(
                redis,
                json,
                meters,
                new VideoReadLoadGuard(meters, new PrimaryReadBudget(meters, 6, 10)),
                new RedisReadCircuit(meters, "kiravideo.video.redis.circuit"),
                local,
                clock);
    }

    @SuppressWarnings("unchecked")
    private ValueOperations<String, String> redisValues() {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(eq(KEY + ":lock"), any(), eq(Duration.ofSeconds(2)))).thenReturn(true);
        return ops;
    }

    private static PublicVideoSnapshot video(String status, String title) {
        var now = LocalDateTime.of(2026, 12, 7, 12, 0);
        var view =
                new VideoView(
                        42, 7, title, "", status, true, true, false, "PENDING", false, false, now,
                        now);
        return new PublicVideoSnapshot(view, "hls/42/", 10L, null, true, false);
    }

    @Test
    void draftIsNotStoredEvenWhenRedisIsDown() {
        var ops = redisValues();
        when(ops.get(KEY)).thenThrow(new DataAccessResourceFailureException("down"));
        var cache = details();
        var draft = new Draft(7L);
        assertThat(cache.get(42, false, () -> draft)).isEqualTo(draft);
        assertThat(local.missing(42)).isFalse();
        assertThat(local.detail(42, 0)).isNull();
        verify(ops, never()).set(any(), any(), any(Duration.class));
    }

    @Test
    void onlyMissingRowsAreNegativeCachedAndOnlyForGuests() {
        var ops = redisValues();
        var cache = details();
        var draft = new Draft(7L);
        assertThat(cache.get(42, false, () -> draft)).isEqualTo(draft);
        assertThat(local.missing(42)).isFalse();
        assertThat(local.detail(42, 0)).isNull();
        assertThat(cache.get(42, false, () -> Status.MISSING)).isEqualTo(Status.MISSING);
        assertThat(local.missing(42)).isTrue();
        assertThat(
                        cache.get(
                                42,
                                true,
                                () -> {
                                    throw new AssertionError("negative hit must not reload");
                                }))
                .isEqualTo(Status.MISSING);
        assertThat(cache.get(42, false, () -> draft)).isEqualTo(draft);
        verify(ops, never()).set(any(), any(), any(Duration.class));
        cache.invalidate(new VideoVisibilityChanged(42));
        assertThat(local.missing(42)).isFalse();
    }

    @Test
    void afterCommitInvalidationTouchesOnlyLocalMemory() {
        var cache = details();
        var old = new VideoLocalCache.Detail(video("PUBLISHED", "old"), 5000);
        local.detail(old);
        cache.invalidate(new VideoVisibilityChanged(42));
        assertThat(local.detail(42, 0)).isNull();
        local.detail(old);
        cache.invalidate(new VideoCatalogChanged(42));
        assertThat(local.detail(42, 0)).isNull();
        verifyNoInteractions(redis);
    }

    @Test
    void lateRefillAndPromotionCannotRestartTheWindow() {
        var ops = redisValues();
        var cache = details();
        var old = new Published(video("PUBLISHED", "old"));
        var fresh = new Published(video("PUBLISHED", "new"));
        when(clock.millis()).thenReturn(1000L);
        assertThat(
                        cache.get(
                                42,
                                true,
                                () -> {
                                    cache.invalidate(new VideoVisibilityChanged(42));
                                    when(clock.millis()).thenReturn(5800L);
                                    return old;
                                }))
                .isEqualTo(old);
        var encoded = ArgumentCaptor.forClass(String.class);
        verify(ops).set(eq(KEY), encoded.capture(), eq(Duration.ofMillis(200)));
        local.evict(42);
        when(ops.get(KEY)).thenReturn(encoded.getValue());
        when(clock.millis()).thenReturn(5999L);
        assertThat(cache.get(42, false, () -> fresh)).isEqualTo(old);
        assertThat(cache.get(42, true, () -> fresh)).isEqualTo(old);
        when(clock.millis()).thenReturn(6000L);
        assertThat(cache.get(42, true, () -> fresh)).isEqualTo(fresh);
        verify(ops, times(2)).set(eq(KEY), any(), any(Duration.class));
    }

    @Test
    void expiredFlightRequestsFreshReadAndCannotRepopulateEitherTier() {
        var ops = redisValues();
        var cache = details();
        assertThat(
                        cache.get(
                                42,
                                true,
                                () -> {
                                    when(clock.millis()).thenReturn(5000L);
                                    return new Published(video("PUBLISHED", "old"));
                                }))
                .isEqualTo(Status.BYPASS);
        assertThat(local.detail(42, 0)).isNull();
        verify(ops, never()).set(eq(KEY), any(), any(Duration.class));
    }

    @Test
    void rejectsDraftOrInconsistentPayloadInRedisAndFromPublicLoader() {
        var ops = redisValues();
        var draft = video("DRAFT", "private");
        when(ops.get(KEY))
                .thenReturn(json.writeValueAsString(new VideoLocalCache.Detail(draft, 5000)));
        var cache = details();
        assertThat(cache.get(42, true, () -> new Published(draft))).isEqualTo(Status.MISSING);
        assertThat(local.missing(42)).isFalse();
        assertThat(local.detail(42, 0)).isNull();

        var now = LocalDateTime.of(2026, 12, 7, 12, 0);
        var missingHls =
                new PublicVideoSnapshot(
                        new VideoView(
                                42,
                                7,
                                "bad",
                                "",
                                "PUBLISHED",
                                true,
                                true,
                                false,
                                "PENDING",
                                false,
                                false,
                                now,
                                now),
                        null,
                        10L,
                        null,
                        false,
                        false);
        var missingTrack =
                new PublicVideoSnapshot(
                        new VideoView(
                                42,
                                7,
                                "bad",
                                "",
                                "PUBLISHED",
                                true,
                                true,
                                true,
                                "READY",
                                false,
                                false,
                                now,
                                now),
                        "hls/42/",
                        10L,
                        null,
                        true,
                        false);
        var coverWithoutHls =
                new PublicVideoSnapshot(
                        new VideoView(
                                42,
                                7,
                                "bad",
                                "",
                                "PUBLISHED",
                                true,
                                false,
                                false,
                                "PENDING",
                                false,
                                false,
                                now,
                                now),
                        null,
                        10L,
                        null,
                        true,
                        false);
        var pendingWithTrack =
                new PublicVideoSnapshot(
                        new VideoView(
                                42,
                                7,
                                "bad",
                                "",
                                "PUBLISHED",
                                true,
                                true,
                                false,
                                "PENDING",
                                false,
                                false,
                                now,
                                now),
                        "hls/42/",
                        10L,
                        99L,
                        true,
                        false);
        var noSpeechWithTrack =
                new PublicVideoSnapshot(
                        new VideoView(
                                42,
                                7,
                                "bad",
                                "",
                                "PUBLISHED",
                                true,
                                true,
                                false,
                                "NO_SPEECH",
                                false,
                                false,
                                now,
                                now),
                        "hls/42/",
                        10L,
                        99L,
                        true,
                        false);
        for (var invalid :
                List.of(
                        missingHls,
                        missingTrack,
                        coverWithoutHls,
                        pendingWithTrack,
                        noSpeechWithTrack)) {
            when(ops.get(KEY))
                    .thenReturn(json.writeValueAsString(new VideoLocalCache.Detail(invalid, 5000)));
            assertThat(cache.get(42, true, () -> new Published(invalid))).isEqualTo(Status.MISSING);
        }
        verify(ops, never()).set(eq(KEY), any(), any(Duration.class));

        var validReady =
                new PublicVideoSnapshot(
                        new VideoView(
                                42,
                                7,
                                "ready",
                                "",
                                "PUBLISHED",
                                true,
                                true,
                                true,
                                "READY",
                                true,
                                true,
                                now,
                                now),
                        "hls/42/",
                        10L,
                        99L,
                        true,
                        false);
        var validNoSpeech =
                new PublicVideoSnapshot(
                        new VideoView(
                                42,
                                7,
                                "silent",
                                "",
                                "PUBLISHED",
                                true,
                                true,
                                false,
                                "NO_SPEECH",
                                false,
                                false,
                                now,
                                now),
                        "hls/42/",
                        10L,
                        null,
                        true,
                        false);
        when(clock.millis()).thenReturn(1000L);
        for (var valid : List.of(validReady, validNoSpeech)) {
            local.evict(42);
            when(ops.get(KEY))
                    .thenReturn(json.writeValueAsString(new VideoLocalCache.Detail(valid, 5000)));
            assertThat(cache.get(42, true, () -> Status.MISSING)).isEqualTo(new Published(valid));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void catalogCachePreservesEnvelopeCrc32SupersededAndStrictPrewarm() {
        var meters = new SimpleMeterRegistry();
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(redis.execute(any(RedisScript.class), anyList(), any())).thenReturn(1L);
        var circuit = new RedisReadCircuit(meters, "kiravideo.video.redis.circuit");
        var local = new VideoLocalCache(meters);
        var cache = new CatalogCache(redis, JsonMapper.builder().build(), circuit, local, meters);

        var now = LocalDateTime.of(2026, 12, 7, 12, 0, 0);
        var view =
                new VideoView(
                        10,
                        1,
                        "video",
                        "",
                        "PUBLISHED",
                        true,
                        true,
                        false,
                        "PENDING",
                        false,
                        false,
                        now,
                        now);
        var page = new CatalogPage(List.of(view), null);
        var snapshot = CatalogSnapshot.page(page);
        String key = "kiravideo:catalog:v3:page:" + snapshot.fingerprint();
        String lockKey = key + ":lock";

        // Corrupt entry in Redis is deleted and rebuilt with valid CRC32 envelope.
        when(ops.get(key)).thenReturn("badcrc\n{}", null, null);
        when(ops.setIfAbsent(eq(lockKey), any(), eq(Duration.ofSeconds(2)))).thenReturn(true);

        byte[] body = cache.get(snapshot, true, () -> page, false);

        assertThat(new String(body, StandardCharsets.UTF_8)).contains("\"title\":\"video\"");
        verify(redis).delete(key);
        var storedValue = ArgumentCaptor.forClass(String.class);
        var storedTtl = ArgumentCaptor.forClass(Duration.class);
        verify(ops).set(eq(key), storedValue.capture(), storedTtl.capture());
        assertThat(storedTtl.getValue()).isBetween(Duration.ofSeconds(8), Duration.ofSeconds(12));
        assertThat(
                        meters.get("kiravideo.video.catalog.cache")
                                .tag("outcome", "corrupt")
                                .counter()
                                .count())
                .isEqualTo(1.0);

        // A fresh L1 can decode the stored Redis CRC32 envelope as an L2 hit.
        var freshLocal = new VideoLocalCache(meters);
        var peer =
                new CatalogCache(redis, JsonMapper.builder().build(), circuit, freshLocal, meters);
        when(ops.get(key)).thenReturn(storedValue.getValue());
        byte[] hitBody =
                peer.get(
                        snapshot,
                        true,
                        () -> {
                            throw new AssertionError("expected L2 hit");
                        },
                        false);
        assertThat(hitBody).isEqualTo(body);

        // Superseded page is returned without writing to Redis.
        var otherSnapshot =
                CatalogSnapshot.hints(
                        List.of(new VideoReadQueries.Revision(99, now, false, false)));
        String otherKey = "kiravideo:catalog:v3:page:" + otherSnapshot.fingerprint();
        when(ops.get(otherKey)).thenReturn(null);
        when(ops.setIfAbsent(eq(otherKey + ":lock"), any(), eq(Duration.ofSeconds(2))))
                .thenReturn(true);

        cache.get(otherSnapshot, true, () -> page, false);

        verify(ops, never()).set(eq(otherKey), any(), any(Duration.class));
        assertThat(
                        meters.get("kiravideo.video.catalog.cache")
                                .tag("outcome", "superseded")
                                .counter()
                                .count())
                .isEqualTo(1.0);

        // Strict prewarm rethrows Unavailable when Redis fails.
        when(ops.get(otherKey)).thenThrow(new DataAccessResourceFailureException("redis-down"));
        assertThatThrownBy(() -> cache.get(otherSnapshot, true, () -> page, true))
                .isInstanceOf(RedisReadCircuit.Unavailable.class);
        verify(redis, times(2)).execute(any(RedisScript.class), anyList(), any());
    }

    @Test
    void videoCacheConfigurationRegistersRedisReadCircuitOnlyWhenFeatureEnabledOutsideWorker() {
        var runner =
                new ApplicationContextRunner()
                        .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                        .withUserConfiguration(VideoLocalCache.class);

        runner.withPropertyValues(
                        "spring.profiles.active=api", "kiravideo.features.video-cache=true")
                .run(
                        context -> {
                            assertThat(context).hasSingleBean(VideoLocalCache.class);
                            assertThat(context).hasSingleBean(RedisReadCircuit.class);
                            var circuit = context.getBean(RedisReadCircuit.class);
                            var meters = context.getBean(MeterRegistry.class);
                            assertThatThrownBy(
                                            () ->
                                                    circuit.call(
                                                            () -> {
                                                                throw new DataAccessResourceFailureException(
                                                                        "down");
                                                            }))
                                    .isInstanceOf(RedisReadCircuit.Unavailable.class);
                            assertThat(
                                            meters.get("kiravideo.video.redis.circuit")
                                                    .tag("outcome", "opened")
                                                    .counter()
                                                    .count())
                                    .isEqualTo(1.0);
                        });

        runner.withPropertyValues(
                        "spring.profiles.active=api", "kiravideo.features.video-cache=false")
                .run(
                        context -> {
                            assertThat(context).doesNotHaveBean(VideoLocalCache.class);
                            assertThat(context).doesNotHaveBean(RedisReadCircuit.class);
                        });

        runner.withPropertyValues(
                        "spring.profiles.active=worker", "kiravideo.features.video-cache=true")
                .run(
                        context -> {
                            assertThat(context).doesNotHaveBean(VideoLocalCache.class);
                            assertThat(context).doesNotHaveBean(RedisReadCircuit.class);
                        });
    }
}
