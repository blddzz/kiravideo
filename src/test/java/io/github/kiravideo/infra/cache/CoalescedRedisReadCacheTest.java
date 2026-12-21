package io.github.kiravideo.infra.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Decoded;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Loaded;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.LocalEntry;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Outcome;
import io.github.kiravideo.infra.cache.CoalescedRedisReadCache.Request;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

class CoalescedRedisReadCacheTest {
    private static final String KEY = "test:item:1";
    private static final String LOCK_KEY = KEY + ":lock";

    private static final class CustomBusyException extends RuntimeException {
        CustomBusyException() {
            super("custom-busy");
        }
    }

    @Test
    void l1HitReturnsCachedValueWithoutTouchingRedisOrLoaderUnlessRequireRedis() {
        var redis = mockRedis();
        var ops = redis.opsForValue();
        var outcomes = Collections.synchronizedList(new ArrayList<Outcome>());
        var cache = newCache(redis, newCircuit(new AtomicLong(1_000L)), 3, outcomes);
        Cache<String, String> l1 = Caffeine.newBuilder().maximumSize(16).build();
        l1.put(KEY, "from-l1");
        var loads = new AtomicInteger();

        String hit =
                cache.get(
                        new Request<>(
                                KEY,
                                KEY,
                                false,
                                LocalEntry.of(l1, KEY),
                                Decoded::hit,
                                () -> {
                                    loads.incrementAndGet();
                                    return Loaded.cacheable(
                                            "from-loader",
                                            "from-loader",
                                            Duration.ofSeconds(10),
                                            () -> l1.put(KEY, "from-loader"));
                                }));

        assertThat(hit).isEqualTo("from-l1");
        assertThat(loads.get()).isZero();
        assertThat(outcomes).containsExactly(Outcome.L1_HIT);
        verifyNoInteractions(ops);

        when(ops.get(KEY)).thenReturn("from-l2");
        String strictHit =
                cache.get(
                        new Request<>(
                                KEY,
                                KEY,
                                true,
                                LocalEntry.of(l1, KEY),
                                Decoded::hit,
                                () -> {
                                    loads.incrementAndGet();
                                    return Loaded.cacheable(
                                            "from-loader", "from-loader", Duration.ofSeconds(10));
                                }));

        assertThat(strictHit).isEqualTo("from-l2");
        assertThat(l1.getIfPresent(KEY)).isEqualTo("from-l2");
        assertThat(loads.get()).isZero();
        assertThat(outcomes).containsExactly(Outcome.L1_HIT, Outcome.L2_HIT);
    }

    @Test
    void l2HitPopulatesL1AndCorruptEntryDeletesAndRebuilds() {
        var redis = mockRedis();
        var ops = redis.opsForValue();
        var outcomes = Collections.synchronizedList(new ArrayList<Outcome>());
        var cache = newCache(redis, newCircuit(new AtomicLong(1_000L)), 3, outcomes);
        Cache<String, String> l1 = Caffeine.newBuilder().maximumSize(16).build();

        when(ops.get(KEY)).thenReturn("good:v1");
        String hit =
                cache.get(
                        new Request<>(
                                KEY,
                                KEY,
                                false,
                                LocalEntry.of(l1, KEY),
                                raw ->
                                        raw.startsWith("good:")
                                                ? Decoded.hit(raw.substring(5))
                                                : Decoded.corrupt(true),
                                () -> {
                                    throw new AssertionError("loader must not run on L2 hit");
                                }));

        assertThat(hit).isEqualTo("v1");
        assertThat(l1.getIfPresent(KEY)).isEqualTo("v1");
        assertThat(outcomes).containsExactly(Outcome.L2_HIT);

        l1.invalidateAll();
        outcomes.clear();
        when(ops.get(KEY)).thenReturn("corrupt", (String) null);
        when(ops.setIfAbsent(eq(LOCK_KEY), any(), eq(Duration.ofSeconds(2)))).thenReturn(true);

        String rebuilt =
                cache.get(
                        new Request<>(
                                KEY,
                                KEY,
                                false,
                                LocalEntry.of(l1, KEY),
                                raw ->
                                        raw.startsWith("good:")
                                                ? Decoded.hit(raw.substring(5))
                                                : Decoded.corrupt(true),
                                () ->
                                        Loaded.cacheable(
                                                "v2",
                                                "good:v2",
                                                Duration.ofSeconds(9),
                                                () -> l1.put(KEY, "v2"))));

        assertThat(rebuilt).isEqualTo("v2");
        assertThat(l1.getIfPresent(KEY)).isEqualTo("v2");
        verify(redis).delete(KEY);
        verify(ops).set(KEY, "good:v2", Duration.ofSeconds(9));
        assertThat(outcomes).containsExactly(Outcome.CORRUPT, Outcome.LOAD);
    }

    @Test
    void singleFlightCoalescesConcurrentLocalCallersAndTimesOutFollowersWithBusyException()
            throws Exception {
        var redis = mockRedis();
        var ops = redis.opsForValue();
        when(ops.get(KEY)).thenReturn(null);
        when(ops.setIfAbsent(eq(LOCK_KEY), any(), eq(Duration.ofSeconds(2)))).thenReturn(true);
        var outcomes = Collections.synchronizedList(new ArrayList<Outcome>());
        var followersJoined = new CountDownLatch(3);
        var cache =
                new CoalescedRedisReadCache<String>(
                        redis,
                        newCircuit(new AtomicLong(1_000L)),
                        Duration.ofSeconds(2),
                        3,
                        Duration.ZERO,
                        Duration.ofSeconds(3),
                        () -> "tok-1",
                        CustomBusyException::new,
                        outcome -> {
                            outcomes.add(outcome);
                            if (outcome == Outcome.COALESCED) {
                                followersJoined.countDown();
                            }
                        });
        var leaderEntered = new CountDownLatch(1);
        var releaseLeader = new CountDownLatch(1);
        var loads = new AtomicInteger();

        try (var pool = Executors.newFixedThreadPool(4)) {
            var leader =
                    pool.submit(
                            () ->
                                    cache.get(
                                            new Request<>(
                                                    KEY,
                                                    KEY,
                                                    false,
                                                    LocalEntry.none(),
                                                    Decoded::hit,
                                                    () -> {
                                                        loads.incrementAndGet();
                                                        leaderEntered.countDown();
                                                        await(releaseLeader);
                                                        return Loaded.cacheable(
                                                                "shared-value",
                                                                "shared-value",
                                                                Duration.ofSeconds(10));
                                                    })));
            assertThat(leaderEntered.await(2, TimeUnit.SECONDS)).isTrue();

            var followers = new ArrayList<Future<String>>();
            for (int i = 0; i < 3; i++) {
                followers.add(
                        pool.submit(
                                () ->
                                        cache.get(
                                                new Request<>(
                                                        KEY,
                                                        KEY,
                                                        false,
                                                        LocalEntry.none(),
                                                        Decoded::hit,
                                                        () -> {
                                                            loads.incrementAndGet();
                                                            return Loaded.cacheable(
                                                                    "unexpected",
                                                                    "unexpected",
                                                                    Duration.ofSeconds(10));
                                                        }))));
            }
            try {
                await(followersJoined);
            } finally {
                releaseLeader.countDown();
            }

            assertThat(leader.get(5, TimeUnit.SECONDS)).isEqualTo("shared-value");
            for (var follower : followers) {
                assertThat(follower.get(5, TimeUnit.SECONDS)).isEqualTo("shared-value");
            }
            assertThat(loads.get()).isEqualTo(1);
            assertThat(outcomes).contains(Outcome.LOAD, Outcome.COALESCED);
            // One initial read and one recheck after the leader acquires the lock.
            verify(ops, org.mockito.Mockito.times(2)).get(KEY);
        }

        // Verify follower timeout throws the caller-provided busy exception.
        var slowCache =
                new CoalescedRedisReadCache<String>(
                        redis,
                        newCircuit(new AtomicLong(1_000L)),
                        Duration.ofSeconds(2),
                        3,
                        Duration.ZERO,
                        Duration.ofMillis(30),
                        () -> "tok-2",
                        CustomBusyException::new,
                        ignored -> {});
        var slowEntered = new CountDownLatch(1);
        var releaseSlow = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var slowLeader =
                    pool.submit(
                            () ->
                                    slowCache.get(
                                            new Request<>(
                                                    KEY,
                                                    "slow-key",
                                                    false,
                                                    LocalEntry.none(),
                                                    Decoded::hit,
                                                    () -> {
                                                        slowEntered.countDown();
                                                        await(releaseSlow);
                                                        return Loaded.cacheable(
                                                                "late",
                                                                "late",
                                                                Duration.ofSeconds(10));
                                                    })));
            assertThat(slowEntered.await(2, TimeUnit.SECONDS)).isTrue();
            try {
                assertThatThrownBy(
                                () ->
                                        slowCache.get(
                                                new Request<>(
                                                        KEY,
                                                        "slow-key",
                                                        false,
                                                        LocalEntry.none(),
                                                        Decoded::hit,
                                                        () -> {
                                                            throw new AssertionError("unreachable");
                                                        })))
                        .isInstanceOf(CustomBusyException.class);
            } finally {
                releaseSlow.countDown();
                assertThat(slowLeader.get(5, TimeUnit.SECONDS)).isEqualTo("late");
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void lockWinnerUnlocksWithOwnerTokenAndSkipsWriteWhenSuperseded() {
        var redis = mockRedis();
        var ops = redis.opsForValue();
        when(ops.get(KEY)).thenReturn(null);
        when(ops.setIfAbsent(LOCK_KEY, "owner-token-1", Duration.ofSeconds(2))).thenReturn(true);
        var outcomes = Collections.synchronizedList(new ArrayList<Outcome>());
        var cache =
                new CoalescedRedisReadCache<String>(
                        redis,
                        newCircuit(new AtomicLong(1_000L)),
                        Duration.ofSeconds(2),
                        3,
                        Duration.ZERO,
                        Duration.ofMillis(200),
                        () -> "owner-token-1",
                        CustomBusyException::new,
                        outcomes::add);
        Cache<String, String> l1 = Caffeine.newBuilder().maximumSize(16).build();

        String superseded =
                cache.get(
                        new Request<>(
                                KEY,
                                KEY,
                                false,
                                LocalEntry.of(l1, KEY),
                                Decoded::hit,
                                () ->
                                        Loaded.superseded(
                                                "fresh-but-moved",
                                                () -> l1.put("other-key", "fresh-but-moved"))));

        assertThat(superseded).isEqualTo("fresh-but-moved");
        assertThat(l1.getIfPresent(KEY)).isNull();
        assertThat(l1.getIfPresent("other-key")).isNull();
        verify(ops, never()).set(any(), any(), any(Duration.class));
        assertThat(outcomes).containsExactly(Outcome.LOAD, Outcome.SUPERSEDED);

        var scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redis).execute(scriptCaptor.capture(), eq(List.of(LOCK_KEY)), eq("owner-token-1"));
        assertThat(scriptCaptor.getValue().getScriptAsString())
                .contains("redis.call('GET', KEYS[1]) == ARGV[1]")
                .contains("redis.call('DEL', KEYS[1])");

        // Loader failure still releases the lock with the exact owner token.
        assertThatThrownBy(
                        () ->
                                cache.get(
                                        new Request<>(
                                                KEY,
                                                KEY,
                                                false,
                                                LocalEntry.none(),
                                                Decoded::hit,
                                                () -> {
                                                    throw new IllegalStateException("loader-boom");
                                                })))
                .isInstanceOf(IllegalStateException.class);
        verify(redis, org.mockito.Mockito.times(2))
                .execute(any(RedisScript.class), eq(List.of(LOCK_KEY)), eq("owner-token-1"));
    }

    @Test
    void lockWaiterAndDoubleCheckReturnSharedHitWithoutCallingOriginLoader() {
        var redis = mockRedis();
        var ops = redis.opsForValue();
        var outcomes = Collections.synchronizedList(new ArrayList<Outcome>());
        var cache = newCache(redis, newCircuit(new AtomicLong(1_000L)), 4, outcomes);
        Cache<String, String> l1 = Caffeine.newBuilder().maximumSize(16).build();

        // Waiter misses the initial read, fails lock, then sees the value filled by a peer.
        when(ops.get(KEY)).thenReturn(null, "filled-by-peer");
        when(ops.setIfAbsent(eq(LOCK_KEY), any(), eq(Duration.ofSeconds(2)))).thenReturn(false);

        String waiterResult =
                cache.get(
                        new Request<>(
                                KEY,
                                KEY,
                                false,
                                LocalEntry.of(l1, KEY),
                                Decoded::hit,
                                () -> {
                                    throw new AssertionError("waiter must not load");
                                }));

        assertThat(waiterResult).isEqualTo("filled-by-peer");
        assertThat(l1.getIfPresent(KEY)).isEqualTo("filled-by-peer");
        assertThat(outcomes).containsExactly(Outcome.SHARED);

        // Double-check hit after acquiring lock returns SHARED and still unlocks.
        l1.invalidateAll();
        outcomes.clear();
        when(ops.get(KEY)).thenReturn(null, "filled-just-before-lock");
        when(ops.setIfAbsent(eq(LOCK_KEY), any(), eq(Duration.ofSeconds(2)))).thenReturn(true);

        String doubleCheckResult =
                cache.get(
                        new Request<>(
                                KEY,
                                KEY,
                                false,
                                LocalEntry.of(l1, KEY),
                                Decoded::hit,
                                () -> {
                                    throw new AssertionError("double-check hit must not load");
                                }));

        assertThat(doubleCheckResult).isEqualTo("filled-just-before-lock");
        assertThat(outcomes).containsExactly(Outcome.SHARED);
        verify(redis).execute(any(RedisScript.class), eq(List.of(LOCK_KEY)), any());
    }

    @Test
    void exhaustedLockRetriesRecordBusyAndThrowCustomException() {
        var redis = mockRedis();
        var ops = redis.opsForValue();
        when(ops.get(KEY)).thenReturn(null);
        when(ops.setIfAbsent(eq(LOCK_KEY), any(), eq(Duration.ofSeconds(2)))).thenReturn(false);
        var outcomes = Collections.synchronizedList(new ArrayList<Outcome>());
        var cache = newCache(redis, newCircuit(new AtomicLong(1_000L)), 3, outcomes);

        assertThatThrownBy(
                        () ->
                                cache.get(
                                        new Request<>(
                                                KEY,
                                                KEY,
                                                false,
                                                LocalEntry.none(),
                                                Decoded::hit,
                                                () -> {
                                                    throw new AssertionError("never reached");
                                                })))
                .isInstanceOf(CustomBusyException.class);

        assertThat(outcomes).containsExactly(Outcome.BUSY);
    }

    @Test
    void openCircuitFallsBackOrRethrowsWhenRequireRedisAndRecoversAfterThreeSeconds() {
        var redis = mockRedis();
        var ops = redis.opsForValue();
        var clock = new AtomicLong(10_000L);
        var circuit = newCircuit(clock);
        var outcomes = Collections.synchronizedList(new ArrayList<Outcome>());
        var cache = newCache(redis, circuit, 3, outcomes);
        Cache<String, String> l1 = Caffeine.newBuilder().maximumSize(16).build();

        when(ops.get(KEY)).thenThrow(new DataAccessResourceFailureException("redis-down"));

        // Non-strict mode falls back to loader and populates L1 even for superseded results.
        String fallback =
                cache.get(
                        new Request<>(
                                KEY,
                                KEY,
                                false,
                                LocalEntry.of(l1, KEY),
                                Decoded::hit,
                                () ->
                                        Loaded.superseded(
                                                "fallback-v1",
                                                () -> l1.put("actual-key", "fallback-v1"))));

        assertThat(fallback).isEqualTo("fallback-v1");
        assertThat(l1.getIfPresent("actual-key")).isEqualTo("fallback-v1");
        assertThat(outcomes).containsExactly(Outcome.FALLBACK, Outcome.LOAD);

        // Strict mode rethrows Unavailable while circuit is open.
        outcomes.clear();
        assertThatThrownBy(
                        () ->
                                cache.get(
                                        new Request<>(
                                                KEY,
                                                KEY,
                                                true,
                                                LocalEntry.of(l1, KEY),
                                                Decoded::hit,
                                                () -> {
                                                    throw new AssertionError(
                                                            "strict mode must not fallback");
                                                })))
                .isInstanceOf(RedisReadCircuit.Unavailable.class);

        // Advance clock by 3s so circuit probes and recovers.
        clock.addAndGet(TimeUnit.SECONDS.toNanos(3));
        l1.invalidateAll();
        outcomes.clear();
        org.mockito.Mockito.reset(ops);
        when(ops.get(KEY)).thenReturn("recovered-v2");

        String recovered =
                cache.get(
                        new Request<>(
                                KEY,
                                KEY,
                                true,
                                LocalEntry.of(l1, KEY),
                                Decoded::hit,
                                () -> {
                                    throw new AssertionError("should hit recovered Redis");
                                }));

        assertThat(recovered).isEqualTo("recovered-v2");
        assertThat(l1.getIfPresent(KEY)).isEqualTo("recovered-v2");
        assertThat(outcomes).containsExactly(Outcome.L2_HIT);

        // Strict mode rethrows when Redis write fails and skips L1 store.
        l1.invalidateAll();
        outcomes.clear();
        org.mockito.Mockito.reset(ops);
        when(ops.get(KEY)).thenReturn(null);
        when(ops.setIfAbsent(eq(LOCK_KEY), any(), eq(Duration.ofSeconds(2)))).thenReturn(true);
        org.mockito.Mockito.doThrow(new DataAccessResourceFailureException("write-down"))
                .when(ops)
                .set(eq(KEY), eq("strict-v3"), eq(Duration.ofSeconds(10)));

        assertThatThrownBy(
                        () ->
                                cache.get(
                                        new Request<>(
                                                KEY,
                                                KEY,
                                                true,
                                                LocalEntry.of(l1, KEY),
                                                Decoded::hit,
                                                () ->
                                                        Loaded.cacheable(
                                                                "strict-v3",
                                                                "strict-v3",
                                                                Duration.ofSeconds(10),
                                                                () -> l1.put(KEY, "strict-v3")))))
                .isInstanceOf(RedisReadCircuit.Unavailable.class);

        assertThat(l1.getIfPresent(KEY)).isNull();
        assertThat(outcomes).containsExactly(Outcome.LOAD, Outcome.WRITE_UNAVAILABLE);
    }

    @SuppressWarnings("unchecked")
    private static StringRedisTemplate mockRedis() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(redis.execute(any(RedisScript.class), anyList(), any())).thenReturn(1L);
        return redis;
    }

    private static RedisReadCircuit newCircuit(AtomicLong clock) {
        return new RedisReadCircuit(new SimpleMeterRegistry(), "test.circuit", clock::get);
    }

    private static CoalescedRedisReadCache<String> newCache(
            StringRedisTemplate redis,
            RedisReadCircuit circuit,
            int maxLockAttempts,
            List<Outcome> outcomes) {
        return new CoalescedRedisReadCache<>(
                redis,
                circuit,
                Duration.ofSeconds(2),
                maxLockAttempts,
                Duration.ZERO,
                Duration.ofMillis(200),
                () -> "test-token",
                CustomBusyException::new,
                outcomes::add);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("latch wait expired");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
