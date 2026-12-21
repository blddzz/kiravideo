package io.github.kiravideo.infra.cache;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.dao.DataAccessException;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Cache-only circuit breaker with bounded cooldown and single-probe half-open recovery. */
public final class RedisReadCircuit {
    private static final long COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(3);

    private final AtomicLong retryAfter = new AtomicLong();
    private final AtomicBoolean probing = new AtomicBoolean();
    private final MeterRegistry meters;
    private final String metricName;
    private final LongSupplier clockNanos;

    public RedisReadCircuit(MeterRegistry meters, String metricName) {
        this(meters, metricName, System::nanoTime);
    }

    public RedisReadCircuit(MeterRegistry meters, String metricName, LongSupplier clockNanos) {
        this.meters = Objects.requireNonNull(meters, "meters");
        this.metricName = Objects.requireNonNull(metricName, "metricName");
        this.clockNanos = Objects.requireNonNull(clockNanos, "clockNanos");
    }

    public <T> T call(Supplier<T> operation) {
        long until = retryAfter.get();
        boolean probe = until != 0;
        if (probe && (clockNanos.getAsLong() - until < 0 || !probing.compareAndSet(false, true))) {
            meters.counter(metricName, "outcome", "short-circuit").increment();
            throw new Unavailable();
        }
        try {
            T value = operation.get();
            if (probe) {
                retryAfter.compareAndSet(until, 0);
            }
            return value;
        } catch (DataAccessException unavailable) {
            long next = clockNanos.getAsLong() + COOLDOWN_NANOS;
            retryAfter.set(next == 0 ? 1L : next);
            meters.counter(metricName, "outcome", "opened").increment();
            throw new Unavailable();
        } finally {
            if (probe) {
                probing.set(false);
            }
        }
    }

    public static final class Unavailable extends RuntimeException {}
}
