package io.github.kiravideo.video.cache;

import io.github.kiravideo.infra.database.PrimaryReads;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Limits full read-model rebuilds, including the fallback when Redis is unavailable. */
@Component
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "video-cache", havingValue = "true")
public final class VideoReadLoadGuard {
    private final Semaphore permits = new Semaphore(4);
    private final Semaphore lookups = new Semaphore(8);
    private final Semaphore searches = new Semaphore(2);
    private final ThreadLocal<Boolean> loading = new ThreadLocal<>();
    private final MeterRegistry meters;
    private final PrimaryReads primary;
    private final Supplier<? extends RuntimeException> busyException;

    @Autowired
    VideoReadLoadGuard(MeterRegistry meters, PrimaryReads primary) {
        this(meters, primary, VideoReadLoadGuard::busy);
    }

    VideoReadLoadGuard(
            MeterRegistry meters,
            PrimaryReads primary,
            Supplier<? extends RuntimeException> busyException) {
        this.meters = meters;
        this.primary = primary;
        this.busyException = Objects.requireNonNull(busyException, "busyException");
    }

    public <T> T load(Supplier<T> loader) {
        if (Boolean.TRUE.equals(loading.get())) {
            return loader.get();
        }
        if (!acquire(permits)) {
            meters.counter("kiravideo.video.read.rebuild", "outcome", "rejected").increment();
            throw busyException.get();
        }
        try {
            loading.set(true);
            return loader.get();
        } finally {
            loading.remove();
            permits.release();
        }
    }

    public <T> T query(Supplier<T> sql) {
        return primary.read("catalog", sql);
    }

    public <T> T catalogLoad(String keyword, Supplier<T> sql) {
        return keyword.isBlank() ? load(() -> query(sql)) : search(keyword, () -> query(sql));
    }

    public <T> T lookup(Supplier<T> loader) {
        return bounded(lookups, "lookup", () -> query(loader));
    }

    public <T> T lookup(String keyword, Supplier<T> sql) {
        return search(keyword, () -> lookup(sql));
    }

    public <T> T search(String keyword, Supplier<T> loader) {
        return keyword.isBlank() ? loader.get() : bounded(searches, "search", loader);
    }

    static ResponseStatusException busy() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "视频列表繁忙，请稍后重试");
    }

    private <T> T bounded(Semaphore budget, String kind, Supplier<T> loader) {
        if (!acquire(budget)) {
            meters.counter("kiravideo.video.read.admission", "kind", kind, "outcome", "rejected")
                    .increment();
            throw busyException.get();
        }
        try {
            return loader.get();
        } finally {
            budget.release();
        }
    }

    private static boolean acquire(Semaphore budget) {
        try {
            return budget.tryAcquire(50, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
