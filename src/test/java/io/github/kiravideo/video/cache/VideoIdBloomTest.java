package io.github.kiravideo.video.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kiravideo.infra.redis.VideoBloomBackend;
import io.github.kiravideo.infra.redis.VideoBloomSettings;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

class VideoIdBloomTest {
    private static final String NAMESPACE_A = "11111111-1111-1111-1111-111111111111";
    private static final String NAMESPACE_B = "22222222-2222-2222-2222-222222222222";

    private StubStore store;
    private StubBackend backend;
    private SimpleMeterRegistry meters;
    private FakeClock clock;
    private VideoIdBloom bloom;

    @BeforeEach
    void setUp() {
        store = new StubStore(NAMESPACE_A);
        backend = new StubBackend();
        meters = new SimpleMeterRegistry();
        clock = new FakeClock(TimeUnit.SECONDS.toNanos(100), 1_700_000_000_000L);
        bloom = newBloom(defaultSettings());
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
        if (bloom != null) {
            bloom.destroy();
        }
    }

    @Test
    void rejectsNonPositiveIdsWithoutTouchingBackend() {
        assertNotFound(() -> bloom.requirePossible(0));
        assertNotFound(() -> bloom.requirePossible(-42));
        assertThat(backend.activeCalls).isZero();
        assertThat(backend.probeCalls).isZero();
    }

    @Test
    void bypassesAdmissionAndRememberMissingInsideActiveTransaction() {
        publishInitialGeneration(10, 1L, 5L);
        backend.probes.put(2L, VideoBloomBackend.Probe.NEGATIVE_CACHED);
        assertNotFound(() -> bloom.requirePossible(2L));

        TransactionSynchronizationManager.setActualTransactionActive(true);
        assertThatCode(() -> bloom.requirePossible(0)).doesNotThrowAnyException();
        assertThatCode(() -> bloom.requirePossible(2L)).doesNotThrowAnyException();
        bloom.rememberMissing(5L);

        assertThat(backend.rememberMissingCalls).isZero();
    }

    @Test
    void bypassesWhenNamespaceIsNotYetInitialized() {
        assertThatCode(() -> bloom.requirePossible(42)).doesNotThrowAnyException();
        assertThat(outcomeCount("bypass")).isEqualTo(1.0);
        assertThat(backend.activeCalls).isZero();
    }

    @Test
    void handlesAllFourProbeOutcomesAndLocalCaches() {
        publishInitialGeneration(100, 1L, 2L, 3L, 4L);
        backend.probes.put(1L, VideoBloomBackend.Probe.POSSIBLE);
        backend.probes.put(2L, VideoBloomBackend.Probe.DEFINITELY_MISSING);
        backend.probes.put(3L, VideoBloomBackend.Probe.NEGATIVE_CACHED);
        backend.probes.put(4L, VideoBloomBackend.Probe.UNTRUSTED);

        // POSSIBLE caches locally for 1s
        assertThatCode(() -> bloom.requirePossible(1L)).doesNotThrowAnyException();
        assertThat(outcomeCount("possible")).isEqualTo(1.0);
        assertThat(backend.probeCalls).isEqualTo(1);

        assertThatCode(() -> bloom.requirePossible(1L)).doesNotThrowAnyException();
        assertThat(outcomeCount("bypass")).isEqualTo(1.0);
        assertThat(backend.probeCalls).isEqualTo(1);

        // DEFINITELY_MISSING rejects with 404
        assertNotFound(() -> bloom.requirePossible(2L));
        assertThat(outcomeCount("rejected")).isEqualTo(1.0);
        assertThat(backend.probeCalls).isEqualTo(2);

        // NEGATIVE_CACHED rejects and populates 1s local negative cache
        assertNotFound(() -> bloom.requirePossible(3L));
        assertThat(outcomeCount("negative-hit")).isEqualTo(1.0);
        assertThat(backend.probeCalls).isEqualTo(3);

        assertNotFound(() -> bloom.requirePossible(3L));
        assertThat(outcomeCount("negative-hit")).isEqualTo(2.0);
        assertThat(backend.probeCalls).isEqualTo(3);

        // Expire 1s local caches via deterministic clock
        clock.advance(Duration.ofSeconds(2));
        assertThatCode(() -> bloom.requirePossible(1L)).doesNotThrowAnyException();
        assertThat(backend.probeCalls).isEqualTo(4);
        assertNotFound(() -> bloom.requirePossible(3L));
        assertThat(backend.probeCalls).isEqualTo(5);

        // UNTRUSTED fails open and opens 3s circuit breaker
        assertThatCode(() -> bloom.requirePossible(4L)).doesNotThrowAnyException();
        assertThat(outcomeCount("untrusted")).isEqualTo(1.0);

        assertThatCode(() -> bloom.requirePossible(2L)).doesNotThrowAnyException();
        assertThat(outcomeCount("circuit-bypass")).isEqualTo(1.0);
        assertThat(backend.probeCalls).isEqualTo(6);
    }

    @Test
    void opensCircuitForThreeSecondsOnBackendFailureAndRecoversDeterministically() {
        publishInitialGeneration(50, 1L);
        backend.probes.put(10L, VideoBloomBackend.Probe.DEFINITELY_MISSING);
        backend.onProbe =
                () -> {
                    throw new IllegalStateException("redis down");
                };

        assertThatCode(() -> bloom.requirePossible(10L)).doesNotThrowAnyException();
        assertThat(outcomeCount("unavailable")).isEqualTo(1.0);

        // Still inside 3s window -> short-circuited
        clock.advance(Duration.ofMillis(2999));
        assertThatCode(() -> bloom.requirePossible(10L)).doesNotThrowAnyException();
        assertThat(outcomeCount("circuit-bypass")).isEqualTo(1.0);
        assertThat(backend.probeCalls).isEqualTo(1);

        // Exactly at 3s -> circuit closes and resumes probing
        backend.onProbe = null;
        clock.advance(Duration.ofMillis(1));
        assertNotFound(() -> bloom.requirePossible(10L));
        assertThat(outcomeCount("rejected")).isEqualTo(1.0);
        assertThat(backend.probeCalls).isEqualTo(2);
    }

    @Test
    void bypassesUncoveredIdsAndAbsentOrUnusableGenerations() {
        publishInitialGeneration(20, 1L, 20L);

        assertThatCode(() -> bloom.requirePossible(21L)).doesNotThrowAnyException();
        assertThat(outcomeCount("uncovered")).isEqualTo(1.0);
        assertThat(backend.probeCalls).isZero();

        // Expire manifest cache and remove active generation from backend
        backend.activeByNamespace.remove(NAMESPACE_A);
        clock.advance(Duration.ofSeconds(2));
        assertThatCode(() -> bloom.requirePossible(5L)).doesNotThrowAnyException();
        assertThat(outcomeCount("uncovered")).isEqualTo(2.0);
        assertThat(backend.probeCalls).isZero();

        // Absent sentinel is cached for 1s so repeated lookups do not hammer backend
        int activeCallsAfterMiss = backend.activeCalls;
        assertThatCode(() -> bloom.requirePossible(6L)).doesNotThrowAnyException();
        assertThat(backend.activeCalls).isEqualTo(activeCallsAfterMiss);
    }

    @Test
    void rememberMissingEvictsPositiveCachesNegativeAndGuardsBoundsAndFailures() {
        publishInitialGeneration(50, 1L, 12L);
        backend.probes.put(12L, VideoBloomBackend.Probe.POSSIBLE);

        // Prime manifest cache and local positive cache for 12
        assertThatCode(() -> bloom.requirePossible(12L)).doesNotThrowAnyException();
        assertThat(backend.probeCalls).isEqualTo(1);

        // Out-of-range IDs are ignored
        bloom.rememberMissing(0);
        bloom.rememberMissing(51);
        assertThat(backend.rememberMissingCalls).isZero();

        // Valid covered ID stores negative, evicts local positive, and populates local negative
        bloom.rememberMissing(12L);
        assertThat(backend.rememberMissingCalls).isEqualTo(1);
        assertThat(outcomeCount("negative-stored")).isEqualTo(1.0);

        assertNotFound(() -> bloom.requirePossible(12L));
        assertThat(outcomeCount("negative-hit")).isEqualTo(1.0);
        assertThat(backend.probeCalls).isEqualTo(1);

        // Backend error during rememberMissing opens 3s circuit
        backend.onRememberMissing =
                () -> {
                    throw new IllegalStateException("redis timeout");
                };
        bloom.rememberMissing(15L);
        assertThatCode(() -> bloom.requirePossible(15L)).doesNotThrowAnyException();
        assertThat(outcomeCount("circuit-bypass")).isEqualTo(1.0);

        // Subsequent rememberMissing while circuit is open is skipped
        int callsWhenCircuitOpen = backend.rememberMissingCalls;
        bloom.rememberMissing(16L);
        assertThat(backend.rememberMissingCalls).isEqualTo(callsWhenCircuitOpen);
    }

    @Test
    void rebuildStreamsBatchesPublishesGenerationAndRespectsCooldown() {
        bloom.destroy();
        bloom =
                newBloom(
                        new VideoBloomSettings(
                                100,
                                0.001,
                                1024 * 1024,
                                2,
                                Duration.ofSeconds(30),
                                Duration.ofMinutes(30),
                                Duration.ofMinutes(2),
                                true));
        store.ids.addAll(List.of(1L, 2L, 3L, 4L, 5L));
        store.upper = 5L;

        bloom.rebuild();

        assertThat(backend.lastLease).isEqualTo(Duration.ofMinutes(5));
        assertThat(backend.beginCalls).isEqualTo(1);
        assertThat(backend.publishCalls).isEqualTo(1);
        assertThat(store.idsCalls).isEqualTo(3);
        assertThat(outcomeCount("published")).isEqualTo(1.0);
        assertThat(buildRowsCount()).isEqualTo(5.0);
        assertThat(backend.activeByNamespace.get(NAMESPACE_A).members())
                .containsExactlyInAnyOrder(1L, 2L, 3L, 4L, 5L);

        // Cooldown prevents immediate second build attempt
        int lockCallsBeforeCooldownCheck = backend.lockCalls;
        bloom.rebuild();
        assertThat(backend.lockCalls).isEqualTo(lockCallsBeforeCooldownCheck);
    }

    @Test
    void rebuildSkipsHealthyUpToDateGenerationAndRebuildsWhenUnhealthyOrStaleOrAdvanced() {
        publishInitialGeneration(10, 1L, 5L, 10L);
        assertThat(backend.publishCalls).isEqualTo(1);

        // Advance past rebuildInterval, same upperId, fresh age, healthy -> skip rebuild
        clock.advance(Duration.ofSeconds(31));
        bloom.rebuild();
        assertThat(backend.healthChecks).isEqualTo(1);
        assertThat(backend.beginCalls).isEqualTo(1);
        assertThat(backend.publishCalls).isEqualTo(1);

        // Unhealthy active generation -> rebuilds immediately (no cooldown was set by skip)
        backend.healthy = false;
        bloom.rebuild();
        assertThat(backend.healthChecks).isEqualTo(2);
        assertThat(backend.publishCalls).isEqualTo(2);

        // Refresh interval elapsed even while healthy -> rebuilds
        backend.healthy = true;
        clock.advance(Duration.ofMinutes(30));
        bloom.rebuild();
        assertThat(backend.publishCalls).isEqualTo(3);

        // Upper ID advanced -> rebuilds without calling health check
        clock.advance(Duration.ofSeconds(31));
        store.ids.add(12L);
        store.upper = 12L;
        int healthChecksBefore = backend.healthChecks;
        bloom.rebuild();
        assertThat(backend.healthChecks).isEqualTo(healthChecksBefore);
        assertThat(backend.publishCalls).isEqualTo(4);
        assertThat(backend.activeByNamespace.get(NAMESPACE_A).upperId()).isEqualTo(12L);
    }

    @Test
    void rebuildFlushesLocalCachesOnNamespaceChange() {
        publishInitialGeneration(50, 1L);
        backend.probes.put(1L, VideoBloomBackend.Probe.POSSIBLE);
        backend.probes.put(2L, VideoBloomBackend.Probe.NEGATIVE_CACHED);

        // Prime manifests, positives, and missing caches under NAMESPACE_A
        assertThatCode(() -> bloom.requirePossible(1L)).doesNotThrowAnyException();
        assertNotFound(() -> bloom.requirePossible(2L));

        // Rotate namespace in store and rebuild
        clock.advance(Duration.ofSeconds(31));
        store.sealNamespace = NAMESPACE_B;
        int publishesBefore = backend.publishCalls;
        bloom.rebuild();

        assertThat(outcomeCount("namespace-changed")).isEqualTo(1.0);
        assertThat(backend.publishCalls).isEqualTo(publishesBefore);

        // Neither stale positive nor stale negative cache survives namespace change
        assertThatCode(() -> bloom.requirePossible(2L)).doesNotThrowAnyException();
        assertThatCode(() -> bloom.requirePossible(1L)).doesNotThrowAnyException();
        assertThat(outcomeCount("uncovered")).isEqualTo(2.0);
    }

    @Test
    void rebuildSkipsEmptyCatalogAndLockContentionWithoutSettingCooldown() {
        store.upper = 0;
        bloom.rebuild();
        assertThat(backend.beginCalls).isZero();
        assertThat(backend.publishCalls).isZero();
        assertThat(outcomeCount("build-deferred")).isZero();

        store.ids.add(1L);
        store.upper = 1L;
        backend.lockAvailable = false;
        bloom.rebuild();
        assertThat(store.sealCalls).isEqualTo(1);
        assertThat(backend.beginCalls).isZero();
        assertThat(outcomeCount("build-deferred")).isZero();

        // Because lock contention did not set cooldown, releasing the lock allows immediate build
        backend.lockAvailable = true;
        bloom.rebuild();
        assertThat(backend.publishCalls).isEqualTo(1);
        assertThat(outcomeCount("published")).isEqualTo(1.0);
    }

    @Test
    void rebuildAbortsWhenCapacityExceeded() {
        bloom.destroy();
        bloom =
                newBloom(
                        new VideoBloomSettings(
                                3,
                                0.001,
                                1024 * 1024,
                                2,
                                Duration.ofSeconds(30),
                                Duration.ofMinutes(30),
                                Duration.ofMinutes(2),
                                true));
        store.ids.addAll(List.of(1L, 2L, 3L, 4L));
        store.upper = 4L;

        bloom.rebuild();

        assertThat(backend.publishCalls).isZero();
        assertThat(outcomeCount("build-deferred")).isEqualTo(1.0);
        assertThat(outcomeCount("published")).isZero();

        // Cooldown applies after deferred build
        int lockCallsBefore = backend.lockCalls;
        bloom.rebuild();
        assertThat(backend.lockCalls).isEqualTo(lockCallsBefore);
    }

    @Test
    void rebuildAbortsWhenBuildTimeoutExceededDuringOrAfterBatchLoop() {
        store.ids.addAll(List.of(1L, 2L));
        store.upper = 2L;
        store.onIdsBatch = () -> clock.advance(Duration.ofMinutes(2));

        bloom.rebuild();

        assertThat(backend.publishCalls).isZero();
        assertThat(outcomeCount("build-deferred")).isEqualTo(1.0);
        assertThat(outcomeCount("published")).isZero();
    }

    @Test
    void rebuildCountsPublishRejectedOnCasConflict() {
        store.ids.addAll(List.of(1L, 2L));
        store.upper = 2L;
        backend.publishResult = false;

        bloom.rebuild();

        assertThat(backend.publishCalls).isEqualTo(1);
        assertThat(outcomeCount("publish-rejected")).isEqualTo(1.0);
        assertThat(outcomeCount("published")).isZero();
        assertThat(buildRowsCount()).isZero();
    }

    @Test
    void absentManifestIsCachedAsUncoveredAndCanBeRebuilt() {
        store.upper = 0;
        bloom.rebuild(); // initialize namespace without publishing

        assertThatCode(() -> bloom.requirePossible(1L)).doesNotThrowAnyException();
        assertThatCode(() -> bloom.requirePossible(2L)).doesNotThrowAnyException();
        assertThat(backend.activeCalls).isEqualTo(1);
        assertThat(backend.probeCalls).isZero();
        assertThat(outcomeCount("uncovered")).isEqualTo(2.0);
        bloom.rememberMissing(1L);
        assertThat(backend.rememberMissingCalls).isZero();

        store.ids.add(1L);
        store.upper = 1L;
        bloom.rebuild();
        assertThat(backend.lastPublishPrevious).isNull();
        assertThat(outcomeCount("published")).isEqualTo(1.0);
    }

    @Test
    void fenceCreationDelegatesToStore() {
        bloom.fenceCreation();
        assertThat(store.fenceCalls).isEqualTo(1);
    }

    private VideoIdBloom newBloom(VideoBloomSettings settings) {
        return new VideoIdBloom(store, backend, settings, meters, clock::nanos, clock::epochMillis);
    }

    private static VideoBloomSettings defaultSettings() {
        return new VideoBloomSettings(
                1000,
                0.001,
                1024 * 1024,
                100,
                Duration.ofSeconds(30),
                Duration.ofMinutes(30),
                Duration.ofMinutes(2),
                true);
    }

    private void publishInitialGeneration(long upperId, Long... ids) {
        store.ids.clear();
        store.ids.addAll(List.of(ids));
        store.upper = upperId;
        bloom.rebuild();
    }

    private double outcomeCount(String outcome) {
        var counter = meters.find("kiravideo.video.bloom").tag("outcome", outcome).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private double buildRowsCount() {
        var counter = meters.find("kiravideo.video.bloom.build.rows").counter();
        return counter == null ? 0.0 : counter.count();
    }

    private static void assertNotFound(Runnable call) {
        assertThatThrownBy(call::run)
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        error -> {
                            assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
                            assertThat(error.getReason()).isEqualTo("视频不存在或无权访问");
                        });
    }

    private static final class FakeClock {
        private long nanos;
        private long epochMillis;

        FakeClock(long nanos, long epochMillis) {
            this.nanos = nanos;
            this.epochMillis = epochMillis;
        }

        long nanos() {
            return nanos;
        }

        long epochMillis() {
            return epochMillis;
        }

        void advance(Duration delta) {
            nanos += delta.toNanos();
            epochMillis += delta.toMillis();
        }
    }

    private static final class StubStore extends VideoBloomStore {
        String namespace;
        String sealNamespace;
        long upper;
        final TreeSet<Long> ids = new TreeSet<>();
        int fenceCalls;
        int sealCalls;
        int idsCalls;
        Runnable onIdsBatch;

        StubStore(String namespace) {
            super(null, null, null);
            this.namespace = namespace;
            this.sealNamespace = namespace;
        }

        @Override
        public void fenceCreation() {
            fenceCalls++;
        }

        @Override
        String namespace() {
            return namespace;
        }

        @Override
        Seal seal() {
            sealCalls++;
            return new Seal(sealNamespace, upper);
        }

        @Override
        List<Long> ids(long after, long upper, int limit) {
            idsCalls++;
            if (onIdsBatch != null) {
                onIdsBatch.run();
            }
            var page = new ArrayList<Long>();
            for (Long id : ids.tailSet(after, false)) {
                if (id > upper || page.size() >= limit) {
                    break;
                }
                page.add(id);
            }
            return page;
        }
    }

    private record StubGeneration(String namespace, long upperId, long builtAt, Set<Long> members)
            implements VideoBloomBackend.Generation {}

    private static final class StubSession implements VideoBloomBackend.BuildSession {
        final String namespace;
        final long upperId;
        final List<Long> added = new ArrayList<>();

        StubSession(String namespace, long upperId) {
            this.namespace = namespace;
            this.upperId = upperId;
        }

        @Override
        public void add(List<Long> ids) {
            added.addAll(ids);
        }
    }

    private final class StubBackend implements VideoBloomBackend {
        final Map<String, StubGeneration> activeByNamespace = new HashMap<>();
        final Map<Long, Probe> probes = new HashMap<>();
        boolean lockAvailable = true;
        boolean healthy = true;
        boolean publishResult = true;
        boolean rememberMissingResult = true;
        int activeCalls;
        int probeCalls;
        int healthChecks;
        int rememberMissingCalls;
        int lockCalls;
        int beginCalls;
        int publishCalls;
        Duration lastLease;
        Generation lastPublishPrevious;
        Supplier<Probe> onProbe;
        Runnable onRememberMissing;

        @Override
        public Generation active(String namespace) {
            activeCalls++;
            return activeByNamespace.get(namespace);
        }

        @Override
        public Probe probe(Generation generation, long videoId) {
            probeCalls++;
            if (onProbe != null) {
                return onProbe.get();
            }
            return probes.getOrDefault(
                    videoId,
                    generation instanceof StubGeneration stub && stub.members().contains(videoId)
                            ? Probe.POSSIBLE
                            : Probe.DEFINITELY_MISSING);
        }

        @Override
        public boolean isGenerationHealthy(Generation generation) {
            healthChecks++;
            return healthy;
        }

        @Override
        public boolean rememberMissing(Generation generation, long videoId) {
            rememberMissingCalls++;
            if (onRememberMissing != null) {
                onRememberMissing.run();
            }
            if (rememberMissingResult) {
                probes.put(videoId, Probe.NEGATIVE_CACHED);
            }
            return rememberMissingResult;
        }

        @Override
        public boolean withBuildLock(String namespace, Duration lease, Runnable work) {
            lockCalls++;
            lastLease = lease;
            if (!lockAvailable) {
                return false;
            }
            work.run();
            return true;
        }

        @Override
        public BuildSession beginBuild(String namespace, long upperId) {
            beginCalls++;
            return new StubSession(namespace, upperId);
        }

        @Override
        public boolean publish(BuildSession session, Generation previous) {
            publishCalls++;
            lastPublishPrevious = previous;
            if (!publishResult) {
                return false;
            }
            var stub = (StubSession) session;
            activeByNamespace.put(
                    stub.namespace,
                    new StubGeneration(
                            stub.namespace,
                            stub.upperId,
                            clock.epochMillis(),
                            Set.copyOf(stub.added)));
            return true;
        }
    }
}
