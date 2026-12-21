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
import io.github.kiravideo.video.VideoAccess;
import io.github.kiravideo.video.VideoAiReadiness;
import io.github.kiravideo.video.VideoReadQueries;
import io.github.kiravideo.video.VideoView;
import io.github.kiravideo.video.VideoVisibilityChanged;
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
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

class PublicVideoCacheInvalidationTest {
    @Test
    void ownerCanStillReadAfterPublicationChangesDuringTheSharedLoad() {
        var meters = new SimpleMeterRegistry();
        var redis = mock(StringRedisTemplate.class);
        var circuit = mock(RedisReadCircuit.class);
        when(circuit.call(any())).thenThrow(new RedisReadCircuit.Unavailable());
        var local = new VideoLocalCache(meters);
        var queries = mock(VideoReadQueries.class);
        var access = mock(VideoAccess.class);
        var readiness = mock(VideoAiReadiness.class);
        var now = LocalDateTime.now();
        var revision = new VideoReadQueries.Revision(42, now, false, false);
        when(queries.detailHint(42, 7L, false, false))
                .thenReturn(new VideoReadQueries.DetailHint(true, null, revision));
        var draft =
                new VideoView(
                        42, 7, "draft", "", "DRAFT", true, true, false, "PENDING", false, false,
                        now, now);
        var cache =
                new PublicVideoCache(
                        redis,
                        queries,
                        access,
                        JsonMapper.builder().build(),
                        meters,
                        new VideoReadLoadGuard(meters, new PrimaryReadBudget(meters, 6, 10)),
                        circuit,
                        local,
                        readiness);

        assertThat(
                        cache.get(
                                42,
                                7L,
                                viewer -> {
                                    if (viewer == null) {
                                        throw VideoAccess.notFound();
                                    }
                                    return draft;
                                }))
                .isEqualTo(draft);
        assertThat(local.missing(42)).isFalse();
        assertThat(local.detail(42, CatalogSnapshot.videoFingerprint(revision))).isNull();
        verifyNoInteractions(redis, access);
    }

    @Test
    void afterCommitInvalidationTouchesOnlyLocalMemory() {
        var redis = mock(StringRedisTemplate.class);
        var circuit = mock(RedisReadCircuit.class);
        var local = mock(VideoLocalCache.class);
        var videos = mock(VideoReadQueries.class);
        var guard = mock(VideoReadLoadGuard.class);
        var cache =
                new PublicVideoCache(
                        redis,
                        videos,
                        mock(VideoAccess.class),
                        JsonMapper.builder().build(),
                        new SimpleMeterRegistry(),
                        guard,
                        circuit,
                        local,
                        mock(VideoAiReadiness.class));

        cache.invalidate(new VideoVisibilityChanged(42));

        verify(local).evict(42);
        verifyNoInteractions(redis, circuit, videos, guard);
    }

    @Test
    void videoFingerprintMatchesBetweenRevisionAndVideoViewAndChangesOnAnyField() {
        var now = LocalDateTime.of(2026, 12, 7, 12, 0, 0);
        var revision = new VideoReadQueries.Revision(42, now, true, false);
        var view =
                new VideoView(
                        42,
                        7,
                        "title",
                        "desc",
                        "PUBLISHED",
                        true,
                        true,
                        true,
                        "READY",
                        true,
                        false,
                        now,
                        now);

        String revFp = CatalogSnapshot.videoFingerprint(revision);
        assertThat(CatalogSnapshot.videoFingerprint(view)).isEqualTo(revFp);
        assertThat(
                        CatalogSnapshot.videoFingerprint(
                                new VideoReadQueries.Revision(43, now, true, false)))
                .isNotEqualTo(revFp);
        assertThat(
                        CatalogSnapshot.videoFingerprint(
                                new VideoReadQueries.Revision(42, now.plusSeconds(1), true, false)))
                .isNotEqualTo(revFp);
        assertThat(
                        CatalogSnapshot.videoFingerprint(
                                new VideoReadQueries.Revision(42, now, false, false)))
                .isNotEqualTo(revFp);
        assertThat(
                        CatalogSnapshot.videoFingerprint(
                                new VideoReadQueries.Revision(42, now, true, true)))
                .isNotEqualTo(revFp);
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishedLoadPopulatesL1AndRedisAndServesSubsequentReadFromL1() {
        var meters = new SimpleMeterRegistry();
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(redis.execute(any(RedisScript.class), anyList(), any())).thenReturn(1L);
        when(ops.get("kiravideo:video:public:42")).thenReturn(null);
        when(ops.setIfAbsent(
                        eq("kiravideo:video:public:42:lock"), any(), eq(Duration.ofSeconds(2))))
                .thenReturn(true);

        var circuit = new RedisReadCircuit(meters, "kiravideo.video.redis.circuit");
        var local = new VideoLocalCache(meters);
        var queries = mock(VideoReadQueries.class);
        var now = LocalDateTime.of(2026, 12, 7, 12, 0, 0);
        var revision = new VideoReadQueries.Revision(42, now, true, true);
        when(queries.detailHint(42, null, false, false))
                .thenReturn(new VideoReadQueries.DetailHint(true, null, revision));
        var published =
                new VideoView(
                        42,
                        7,
                        "hello",
                        "world",
                        "PUBLISHED",
                        true,
                        true,
                        true,
                        "READY",
                        true,
                        true,
                        now,
                        now);
        var cache =
                new PublicVideoCache(
                        redis,
                        queries,
                        mock(VideoAccess.class),
                        JsonMapper.builder().build(),
                        meters,
                        new VideoReadLoadGuard(meters, new PrimaryReadBudget(meters, 6, 10)),
                        circuit,
                        local,
                        mock(VideoAiReadiness.class));
        var loads = new AtomicInteger();

        VideoView first =
                cache.get(
                        42,
                        null,
                        viewer -> {
                            loads.incrementAndGet();
                            return published;
                        });
        VideoView second =
                cache.get(
                        42,
                        null,
                        viewer -> {
                            loads.incrementAndGet();
                            return published;
                        });

        assertThat(first).isEqualTo(published);
        assertThat(second).isEqualTo(published);
        assertThat(loads.get()).isEqualTo(1);
        var ttlCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(ops).set(eq("kiravideo:video:public:42"), any(), ttlCaptor.capture());
        assertThat(ttlCaptor.getValue()).isBetween(Duration.ofSeconds(8), Duration.ofSeconds(12));
        assertThat(
                        meters.get("kiravideo.video.public.cache")
                                .tag("outcome", "load")
                                .counter()
                                .count())
                .isEqualTo(1.0);
        assertThat(
                        meters.get("kiravideo.video.public.cache")
                                .tag("outcome", "hit")
                                .counter()
                                .count())
                .isEqualTo(1.0);
        assertThat(
                        meters.get("kiravideo.video.l1")
                                .tag("kind", "detail")
                                .tag("outcome", "hit")
                                .counter()
                                .count())
                .isEqualTo(1.0);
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
