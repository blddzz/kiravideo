package io.github.kiravideo.video.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import io.github.kiravideo.infra.redis.VideoBloomBackend;
import io.github.kiravideo.infra.redis.VideoBloomSettings;
import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Fail-open ID admission. Covered negatives are terminal before public/private detail branching. */
@Component
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "video-bloom", havingValue = "true")
final class VideoIdBloom implements DisposableBean, VideoIdAdmission {
    private static final Logger log = LoggerFactory.getLogger(VideoIdBloom.class);
    private static final Duration BUILD_LOCK_LEASE = Duration.ofMinutes(5);
    private final VideoBloomStore store;
    private final VideoBloomBackend backend;
    private final VideoBloomSettings settings;
    private final MeterRegistry meters;
    private final LongSupplier nanoTime;
    private final LongSupplier epochMillis;
    private final Cache<String, Optional<VideoBloomBackend.Generation>> manifests;
    private final Cache<Long, Boolean> positives;
    private final Cache<Long, Boolean> missing;
    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(
                    Thread.ofPlatform().daemon().name("video-bloom-build-", 0).factory());
    private final AtomicBoolean queued = new AtomicBoolean();
    private final AtomicLong retryAfter = new AtomicLong();
    private volatile String namespace;
    private volatile long nextBuildAt;

    @Autowired
    VideoIdBloom(
            VideoBloomStore store,
            VideoBloomBackend backend,
            VideoBloomSettings settings,
            MeterRegistry meters) {
        this(store, backend, settings, meters, System::nanoTime, System::currentTimeMillis);
    }

    VideoIdBloom(
            VideoBloomStore store,
            VideoBloomBackend backend,
            VideoBloomSettings settings,
            MeterRegistry meters,
            LongSupplier nanoTime,
            LongSupplier epochMillis) {
        this.store = store;
        this.backend = backend;
        this.settings = settings;
        this.meters = meters;
        this.nanoTime = nanoTime;
        this.epochMillis = epochMillis;
        this.manifests =
                Caffeine.newBuilder()
                        .maximumSize(1)
                        .expireAfterWrite(Duration.ofSeconds(1))
                        .ticker(nanoTime::getAsLong)
                        .build();
        this.positives =
                Caffeine.newBuilder()
                        .maximumSize(4096)
                        .expireAfterWrite(Duration.ofSeconds(1))
                        .ticker(nanoTime::getAsLong)
                        .build();
        this.missing =
                Caffeine.newBuilder()
                        .maximumSize(4096)
                        .expireAfterWrite(Duration.ofSeconds(1))
                        .ticker(nanoTime::getAsLong)
                        .build();
    }

    @Override
    public void requirePossible(long id) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return;
        }
        if (id < 1) {
            throw missing();
        }
        if (missing.getIfPresent(id) != null) {
            count("negative-hit");
            throw missing();
        }
        if (namespace == null || positives.getIfPresent(id) != null) {
            count("bypass");
            return;
        }
        long until = retryAfter.get();
        if (until != 0 && nanoTime.getAsLong() - until < 0) {
            count("circuit-bypass");
            return;
        }
        VideoBloomBackend.Probe probe;
        try {
            var active =
                    manifests
                            .get(namespace, key -> Optional.ofNullable(backend.active(key)))
                            .orElse(null);
            if (active == null || id > active.upperId()) {
                count("uncovered");
                return;
            }
            probe = backend.probe(active, id);
            if (probe == null) {
                probe = VideoBloomBackend.Probe.UNTRUSTED;
            }
            if (probe == VideoBloomBackend.Probe.POSSIBLE) {
                positives.put(id, true);
            }
        } catch (RuntimeException unavailable) {
            retryAfter.set(nanoTime.getAsLong() + TimeUnit.SECONDS.toNanos(3));
            count("unavailable");
            return;
        }
        switch (probe) {
            case NEGATIVE_CACHED -> {
                missing.put(id, true);
                count("negative-hit");
                throw missing();
            }
            case DEFINITELY_MISSING -> {
                count("rejected");
                throw missing();
            }
            case POSSIBLE -> count("possible");
            case UNTRUSTED -> {
                retryAfter.set(nanoTime.getAsLong() + TimeUnit.SECONDS.toNanos(3));
                count("untrusted");
            }
        }
    }

    /** Only a real primary row miss can call this; private-but-existing rows never reach here. */
    @Override
    public void rememberMissing(long id) {
        if (namespace == null || TransactionSynchronizationManager.isActualTransactionActive()) {
            return;
        }
        long until = retryAfter.get();
        if (until != 0 && nanoTime.getAsLong() - until < 0) {
            return;
        }
        var cached = manifests.getIfPresent(namespace);
        var active = cached == null ? null : cached.orElse(null);
        if (active == null || id < 1 || id > active.upperId()) {
            return;
        }
        try {
            if (backend.rememberMissing(active, id)) {
                positives.invalidate(id);
                missing.put(id, true);
                count("negative-stored");
            }
        } catch (RuntimeException unavailable) {
            retryAfter.set(nanoTime.getAsLong() + TimeUnit.SECONDS.toNanos(3));
        }
    }

    @Override
    public void fenceCreation() {
        store.fenceCreation();
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "视频不存在或无权访问");
    }

    @EventListener(ApplicationReadyEvent.class)
    public void ready() {
        probe();
    }

    @Scheduled(fixedDelayString = "${kiravideo.video-bloom.probe-interval:PT30S}")
    public void probe() {
        if (!settings.rebuildEnabled() || !queued.compareAndSet(false, true)) {
            return;
        }
        try {
            executor.execute(
                    () -> {
                        try {
                            rebuild();
                        } finally {
                            queued.set(false);
                        }
                    });
        } catch (RuntimeException stopped) {
            queued.set(false);
            if (!executor.isShutdown()) {
                throw stopped;
            }
        }
    }

    /** Package entry point also used by the paused integration tests; never exposed as an HTTP endpoint. */
    void rebuild() {
        if (nextBuildAt != 0 && nanoTime.getAsLong() - nextBuildAt < 0) {
            return;
        }
        try {
            if (namespace == null) {
                namespace = store.namespace();
            }
            backend.withBuildLock(
                    namespace,
                    BUILD_LOCK_LEASE,
                    () -> {
                        var seal = store.seal();
                        if (!namespace.equals(seal.namespace())) {
                            namespace = seal.namespace();
                            manifests.invalidateAll();
                            positives.invalidateAll();
                            missing.invalidateAll();
                            count("namespace-changed");
                            return;
                        }
                        if (seal.upper() == 0) {
                            return;
                        }
                        var previous = backend.active(namespace);
                        if (previous != null) {
                            long age = epochMillis.getAsLong() - previous.builtAt();
                            if (seal.upper() == previous.upperId()
                                    && age >= 0
                                    && age < settings.refreshInterval().toMillis()
                                    && backend.isGenerationHealthy(previous)) {
                                return;
                            }
                        }
                        nextBuildAt = nanoTime.getAsLong() + settings.rebuildInterval().toNanos();
                        long started = nanoTime.getAsLong();
                        var session = backend.beginBuild(seal.namespace(), seal.upper());
                        long after = 0;
                        long rows = 0;
                        while (after < seal.upper()) {
                            if (Thread.currentThread().isInterrupted()
                                    || nanoTime.getAsLong() - started
                                            >= settings.buildTimeout().toNanos()) {
                                throw new IllegalStateException("Bloom build deadline exceeded");
                            }
                            var ids = store.ids(after, seal.upper(), settings.batchSize());
                            if (ids.isEmpty()) {
                                break;
                            }
                            rows += ids.size();
                            if (rows > settings.capacity()) {
                                throw new IllegalStateException("Bloom capacity exceeded");
                            }
                            session.add(ids);
                            after = ids.getLast();
                        }
                        if (nanoTime.getAsLong() - started >= settings.buildTimeout().toNanos()) {
                            throw new IllegalStateException("Bloom build deadline exceeded");
                        }
                        if (backend.publish(session, previous)) {
                            manifests.invalidateAll();
                            meters.counter("kiravideo.video.bloom.build.rows").increment(rows);
                            count("published");
                        } else {
                            count("publish-rejected");
                        }
                    });
        } catch (RuntimeException unavailable) {
            nextBuildAt = nanoTime.getAsLong() + settings.rebuildInterval().toNanos();
            count("build-deferred");
            log.warn("Video Bloom build deferred cause={}", unavailable.getClass().getSimpleName());
        }
    }

    private void count(String outcome) {
        meters.counter("kiravideo.video.bloom", "outcome", outcome).increment();
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }
}
