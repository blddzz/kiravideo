package io.github.kiravideo.infra.cache;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** One local owner per key; followers wait for its result without starting another origin load. */
public final class SingleFlight<T> {
    private static final Duration DEFAULT_WAIT_TIMEOUT = Duration.ofMillis(200);

    private final ConcurrentHashMap<String, CompletableFuture<T>> active =
            new ConcurrentHashMap<>();
    private final Runnable joined;
    private final Supplier<? extends RuntimeException> busyException;
    private final Duration waitTimeout;

    public SingleFlight(Runnable joined, Supplier<? extends RuntimeException> busyException) {
        this(joined, busyException, DEFAULT_WAIT_TIMEOUT);
    }

    public SingleFlight(
            Runnable joined,
            Supplier<? extends RuntimeException> busyException,
            Duration waitTimeout) {
        this.joined = Objects.requireNonNull(joined, "joined");
        this.busyException = Objects.requireNonNull(busyException, "busyException");
        this.waitTimeout = Objects.requireNonNull(waitTimeout, "waitTimeout");
    }

    public T get(String key, Supplier<T> loader) {
        var owned = new CompletableFuture<T>();
        var existing = active.putIfAbsent(key, owned);
        if (existing != null) {
            joined.run();
            try {
                return existing.get(waitTimeout.toNanos(), TimeUnit.NANOSECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw busyException.get();
            } catch (TimeoutException timeout) {
                throw busyException.get();
            } catch (ExecutionException failed) {
                if (failed.getCause() instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (failed.getCause() instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException(failed.getCause());
            }
        }
        try {
            T result = loader.get();
            owned.complete(result);
            return result;
        } catch (RuntimeException | Error failed) {
            owned.completeExceptionally(failed);
            throw failed;
        } finally {
            active.remove(key, owned);
        }
    }
}
