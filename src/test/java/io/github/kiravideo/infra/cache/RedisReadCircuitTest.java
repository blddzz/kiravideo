package io.github.kiravideo.infra.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

class RedisReadCircuitTest {
    private static final String METRIC = "test.redis.circuit";

    @Test
    void closedCircuitReturnsValueAndDoesNotOpenOnNonDataAccessErrors() {
        var meters = new SimpleMeterRegistry();
        var clock = new AtomicLong(1_000L);
        var circuit = new RedisReadCircuit(meters, METRIC, clock::get);

        assertThat(circuit.call(() -> "ok")).isEqualTo("ok");
        assertThatThrownBy(
                        () ->
                                circuit.call(
                                        () -> {
                                            throw new IllegalStateException("bug");
                                        }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(circuit.call(() -> "still-closed")).isEqualTo("still-closed");
        assertThat(meters.find(METRIC).counters()).isEmpty();
    }

    @Test
    void dataAccessFailureOpensCircuitAndShortCircuitsUntilCooldownExpires() {
        var meters = new SimpleMeterRegistry();
        var clock = new AtomicLong(10_000L);
        var circuit = new RedisReadCircuit(meters, METRIC, clock::get);
        var calls = new AtomicInteger();

        assertThatThrownBy(
                        () ->
                                circuit.call(
                                        () -> {
                                            calls.incrementAndGet();
                                            throw new DataAccessResourceFailureException("down");
                                        }))
                .isInstanceOf(RedisReadCircuit.Unavailable.class);

        clock.addAndGet(TimeUnit.SECONDS.toNanos(3) - 1);
        assertThatThrownBy(
                        () ->
                                circuit.call(
                                        () -> {
                                            calls.incrementAndGet();
                                            return "unreachable";
                                        }))
                .isInstanceOf(RedisReadCircuit.Unavailable.class);

        assertThat(calls.get()).isEqualTo(1);
        assertThat(meters.get(METRIC).tag("outcome", "opened").counter().count()).isEqualTo(1.0);
        assertThat(meters.get(METRIC).tag("outcome", "short-circuit").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void halfOpenAllowsSingleProbeAndClosesOnSuccess() throws Exception {
        var meters = new SimpleMeterRegistry();
        var clock = new AtomicLong(1_000L);
        var circuit = new RedisReadCircuit(meters, METRIC, clock::get);

        assertThatThrownBy(
                        () ->
                                circuit.call(
                                        () -> {
                                            throw new DataAccessResourceFailureException("down");
                                        }))
                .isInstanceOf(RedisReadCircuit.Unavailable.class);

        clock.addAndGet(TimeUnit.SECONDS.toNanos(3));

        var probeEntered = new CountDownLatch(1);
        var releaseProbe = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var probeFuture =
                    pool.submit(
                            () ->
                                    circuit.call(
                                            () -> {
                                                probeEntered.countDown();
                                                try {
                                                    if (!releaseProbe.await(5, TimeUnit.SECONDS)) {
                                                        throw new AssertionError("probe wait");
                                                    }
                                                } catch (InterruptedException interrupted) {
                                                    Thread.currentThread().interrupt();
                                                    throw new AssertionError(interrupted);
                                                }
                                                return "recovered";
                                            }));
            assertThat(probeEntered.await(2, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> circuit.call(() -> "concurrent"))
                    .isInstanceOf(RedisReadCircuit.Unavailable.class);
            assertThat(meters.get(METRIC).tag("outcome", "short-circuit").counter().count())
                    .isEqualTo(1.0);

            releaseProbe.countDown();
            assertThat(probeFuture.get(5, TimeUnit.SECONDS)).isEqualTo("recovered");
        }

        assertThat(circuit.call(() -> "closed-again")).isEqualTo("closed-again");
    }

    @Test
    void failingHalfOpenProbeReopensCircuitForAnotherCooldownWindow() {
        var meters = new SimpleMeterRegistry();
        var clock = new AtomicLong(5_000L);
        var circuit = new RedisReadCircuit(meters, METRIC, clock::get);
        var attempts = new AtomicInteger();

        assertThatThrownBy(
                        () ->
                                circuit.call(
                                        () -> {
                                            attempts.incrementAndGet();
                                            throw new DataAccessResourceFailureException("down-1");
                                        }))
                .isInstanceOf(RedisReadCircuit.Unavailable.class);

        clock.addAndGet(TimeUnit.SECONDS.toNanos(3));
        assertThatThrownBy(
                        () ->
                                circuit.call(
                                        () -> {
                                            attempts.incrementAndGet();
                                            throw new DataAccessResourceFailureException("down-2");
                                        }))
                .isInstanceOf(RedisReadCircuit.Unavailable.class);

        clock.addAndGet(TimeUnit.SECONDS.toNanos(2));
        assertThatThrownBy(
                        () ->
                                circuit.call(
                                        () -> {
                                            attempts.incrementAndGet();
                                            return "still-open";
                                        }))
                .isInstanceOf(RedisReadCircuit.Unavailable.class);

        assertThat(attempts.get()).isEqualTo(2);
        assertThat(meters.get(METRIC).tag("outcome", "opened").counter().count()).isEqualTo(2.0);
        assertThat(meters.get(METRIC).tag("outcome", "short-circuit").counter().count())
                .isEqualTo(1.0);
    }
}
