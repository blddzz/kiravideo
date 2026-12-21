package io.github.kiravideo.infra.database;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Shared bounded SQL permit pool with fair admission, re-entry, and Micrometer metrics. */
public final class SqlPermitPool {
    private static final long ACQUIRE_TIMEOUT_MILLIS = 50L;

    private final Semaphore permits;
    private final ThreadLocal<Boolean> admitted = new ThreadLocal<>();
    private final MeterRegistry meters;
    private final String metricPrefix;
    private final Supplier<? extends Overloaded> overloaded;

    public SqlPermitPool(
            MeterRegistry meters,
            String metricPrefix,
            int concurrency,
            Supplier<? extends Overloaded> overloaded) {
        if (concurrency < 1) {
            throw new IllegalArgumentException("SQL permit concurrency must be positive");
        }
        this.meters = Objects.requireNonNull(meters, "meters");
        this.metricPrefix = Objects.requireNonNull(metricPrefix, "metricPrefix");
        this.overloaded = Objects.requireNonNull(overloaded, "overloaded");
        this.permits = new Semaphore(concurrency, true);
        this.meters.gauge(
                metricPrefix + ".active", permits, value -> concurrency - value.availablePermits());
    }

    public static void validateBudget(int concurrency, int poolSize) {
        if (concurrency < 1 || concurrency >= poolSize) {
            throw new IllegalArgumentException(
                    "Primary read concurrency must be positive and smaller than the API pool");
        }
    }

    public static void validateBudgets(int reads, int critical, int poolSize) {
        if (reads < 1 || critical < 1 || (long) reads + critical >= poolSize) {
            throw new IllegalArgumentException(
                    "Read and critical SQL budgets must leave capacity in the API pool");
        }
    }

    public <T> T execute(String kind, Supplier<T> sql) {
        if (Boolean.TRUE.equals(admitted.get())
                || TransactionSynchronizationManager.isActualTransactionActive()) {
            return sql.get();
        }
        boolean acquired;
        try {
            acquired = permits.tryAcquire(ACQUIRE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            acquired = false;
        }
        if (!acquired) {
            meters.counter(metricPrefix + ".admission", "kind", kind, "outcome", "rejected")
                    .increment();
            throw overloaded.get();
        }
        admitted.set(true);
        try {
            return meters.timer(metricPrefix, "kind", kind).record(sql);
        } finally {
            admitted.remove();
            permits.release();
        }
    }

    public static class Overloaded extends ResponseStatusException {
        public Overloaded(String reason) {
            super(HttpStatus.SERVICE_UNAVAILABLE, reason);
        }
    }
}
