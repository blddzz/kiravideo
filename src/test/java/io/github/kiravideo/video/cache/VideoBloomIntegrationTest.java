package io.github.kiravideo.video.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kiravideo.KiraVideoApplication;
import io.github.kiravideo.infra.database.PrimaryReadBudget;
import io.github.kiravideo.infra.redis.VideoBloomBackend;
import io.github.kiravideo.infra.redis.VideoBloomRedis;
import io.github.kiravideo.video.VideoAccess;
import io.github.kiravideo.video.VideoCommandService;
import io.github.kiravideo.video.VideoQueryService;

import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Paused in this task: compile only. Exercises actual Redisson/Redis, MySQL barriers and the signed-in fallback. */
@Testcontainers(disabledWithoutDocker = true)
class VideoBloomIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:7.4.10-alpine")
                    .withCommand("redis-server", "--requirepass", "bloom-fixture-only")
                    .withExposedPorts(6379);

    @Test
    void comparesSdkLayoutAndProtectsNewIdsPartialGenerationsAndDatabaseFallback()
            throws Exception {
        try (var app =
                        SpringApplication.run(
                                KiraVideoApplication.class,
                                "--server.port=0",
                                "--spring.profiles.active=api",
                                "--kiravideo.features.video-cache=true",
                                "--kiravideo.features.video-bloom=true",
                                "--kiravideo.video-bloom.rebuild-enabled=false",
                                "--kiravideo.tasks.messaging-enabled=false",
                                "--kiravideo.upload.recovery-enabled=false",
                                "--kiravideo.media.cleanup-enabled=false",
                                "--kiravideo.ai.cleanup-enabled=false",
                                "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                                "--spring.datasource.username=" + MYSQL.getUsername(),
                                "--spring.datasource.password=" + MYSQL.getPassword(),
                                "--spring.data.redis.host=" + REDIS.getHost(),
                                "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                                "--spring.data.redis.password=bloom-fixture-only");
                var threads = Executors.newFixedThreadPool(6)) {
            var jdbc = app.getBean(JdbcTemplate.class);
            var commands = app.getBean(VideoCommandService.class);
            var queries = app.getBean(VideoQueryService.class);
            var store = app.getBean(VideoBloomStore.class);
            var gate = app.getBean(VideoIdBloom.class);
            var redis = app.getBean(VideoBloomRedis.class);
            var client = app.getBean("videoBloomRedisson", RedissonClient.class);
            var reads = app.getBean(PrimaryReadBudget.class);
            var transaction =
                    new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            jdbc.update(
                    "INSERT INTO users (id, username, password_hash) VALUES (1, 'bloom_owner', 'unused')");
            var first = commands.create(1, "first", "", null);
            // Before the first generation only: create a sparse historic range, then use normal
            // auto-increment creates.
            jdbc.update(
                    "INSERT INTO videos (id, author_id, title, description) VALUES (1000, 1, 'legacy', '')");
            gate.rebuild();
            String namespace = store.namespace();
            var active = redis.active(namespace);
            assertThat(active.manifest().upperId()).isEqualTo(1000);
            assertThat(redis.query(active, first.id())).isEqualTo(1);

            // Compare the SDK's independent contains implementation with the guarded layout across
            // many IDs.
            var sdk =
                    client.<String>getBloomFilter(
                            active.manifest().name(),
                            org.redisson.client.codec.StringCodec.INSTANCE);
            long missing = 0;
            for (long id = 1; id <= 100; id++) {
                boolean present = sdk.contains(Long.toString(id));
                assertThat(redis.query(active, id)).isEqualTo(present ? 1 : 0);
                if (id != first.id() && !present) {
                    missing = id;
                }
            }
            assertThat(missing).isPositive();
            long absent = missing;
            var entered = new CountDownLatch(6);
            var release = new CountDownLatch(1);
            var readers = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 6; i++) {
                readers.add(
                        threads.submit(
                                () ->
                                        reads.read(
                                                "fixture",
                                                () -> {
                                                    entered.countDown();
                                                    waitFor(release);
                                                    return null;
                                                })));
            }
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                // A covered negative must not reach the signed-in private fallback / primary pool.
                assertThatThrownBy(() -> queries.detail(absent, 1L))
                        .isInstanceOfSatisfying(
                                ResponseStatusException.class,
                                error -> assertThat(error.getStatusCode().value()).isEqualTo(404));
                assertThat(client.getBucket("kiravideo:video:public:" + absent).isExists())
                        .isFalse();
                // Positive Bloom membership never bypasses primary visibility validation.
                assertThatThrownBy(() -> queries.detail(first.id(), null))
                        .isInstanceOfSatisfying(
                                ResponseStatusException.class,
                                error -> assertThat(error.getStatusCode().value()).isEqualTo(503));
            } finally {
                release.countDown();
            }
            for (var reader : readers) {
                reader.get(5, TimeUnit.SECONDS);
            }

            var fresh = commands.create(1, "new", "", null);
            assertThat(fresh.id()).isGreaterThan(active.manifest().upperId());
            double admissionCount =
                    admissionCount(app.getBean(io.micrometer.core.instrument.MeterRegistry.class));
            assertThat(queries.detail(fresh.id(), 1L).id()).isEqualTo(fresh.id());
            assertThat(
                            admissionCount(
                                    app.getBean(io.micrometer.core.instrument.MeterRegistry.class)))
                    .isEqualTo(admissionCount + 1);
            assertThat(client.getBucket("kiravideo:video:public:" + fresh.id()).isExists())
                    .isFalse();
            assertThat(
                            client.getBucket("kiravideo:video:public:" + fresh.id() + ":missing")
                                    .isExists())
                    .isFalse();
            assertThatThrownBy(() -> queries.detail(fresh.id(), null))
                    .isInstanceOfSatisfying(
                            ResponseStatusException.class,
                            error -> assertThat(error.getStatusCode().value()).isEqualTo(404));

            // A covered private draft is not a global negative; its author still reads it after a
            // guest's 404.
            assertThatThrownBy(() -> queries.detail(first.id(), null))
                    .isInstanceOf(ResponseStatusException.class);
            assertThat(
                            client.getBucket(VideoBloomRedis.missingKey(namespace, first.id()))
                                    .isExists())
                    .isFalse();
            assertThat(queries.detail(first.id(), 1L).id()).isEqualTo(first.id());
            var access = app.getBean(VideoAccess.class);
            jdbc.update("UPDATE videos SET deleted_at = CURRENT_TIMESTAMP WHERE id = 1000");
            assertThatThrownBy(() -> access.activeSnapshot(1000))
                    .isInstanceOf(ResponseStatusException.class);
            assertThat(redis.query(active, 1000)).isEqualTo(-2);
            assertThat(
                            client.getBucket(VideoBloomRedis.missingKey(namespace, 1000))
                                    .remainTimeToLive())
                    .isBetween(1L, 2000L);
            assertThatThrownBy(() -> gate.requirePossible(1000))
                    .isInstanceOf(ResponseStatusException.class);
            long futureId = fresh.id() + 1;
            assertThatThrownBy(() -> access.activeSnapshot(futureId))
                    .isInstanceOf(ResponseStatusException.class);
            assertThat(client.getBucket(VideoBloomRedis.missingKey(namespace, futureId)).isExists())
                    .isFalse();

            // Losing an early build batch must not publish a valid-looking but incomplete
            // generation.
            var broken = redis.begin(namespace, fresh.id());
            redis.add(broken, List.of(first.id()));
            client.getBucket(broken.manifest().name()).delete();
            redis.add(broken, List.of(fresh.id()));
            assertThat(redis.publish(broken, active)).isFalse();
            assertThat(redis.active(namespace).raw()).isEqualTo(active.raw());

            // Partial eviction of a READY generation is UNKNOWN, never a Bloom negative.
            client.getBucket(active.manifest().name()).delete();
            assertThat(redis.query(active, absent)).isEqualTo(-1);
            assertThatCode(() -> gate.requirePossible(absent)).doesNotThrowAnyException();
            var replacement = redis.begin(namespace, fresh.id());
            redis.add(replacement, List.of(first.id(), 1000L, fresh.id()));
            assertThat(redis.publish(replacement, active)).isTrue();
            var next = redis.active(namespace);
            assertThat(redis.query(next, fresh.id())).isEqualTo(1);
            client.getBucket(next.manifest().configName()).delete();
            assertThat(redis.query(next, absent)).isEqualTo(-1);

            // A corrupt manifest is hidden at the seam but can be replaced by a builder.
            var activeBucket =
                    client.<String>getBucket(
                            "kiravideo:video:bloom:v1:{" + namespace + "}:active",
                            StringCodec.INSTANCE);
            activeBucket.set("{broken");
            VideoBloomBackend backend = redis;
            assertThat(backend.active(namespace)).isNull();
            var repaired = backend.beginBuild(namespace, fresh.id());
            var racing = backend.beginBuild(namespace, fresh.id());
            repaired.add(List.of(first.id(), 1000L, fresh.id()));
            racing.add(List.of(first.id(), 1000L, fresh.id()));
            assertThat(backend.publish(repaired, null)).isTrue();
            String winningManifest = activeBucket.get();
            assertThat(backend.publish(racing, null)).isFalse();
            assertThat(activeBucket.get()).isEqualTo(winningManifest);
            assertThat(backend.probe(backend.active(namespace), fresh.id()))
                    .isEqualTo(VideoBloomBackend.Probe.POSSIBLE);

            // Sealing waits for a lower, allocated-but-not-yet-committed ID, rather than skipping
            // that hole.
            var holding = new CountDownLatch(1);
            var commit = new CountDownLatch(1);
            var creator =
                    threads.submit(
                            () ->
                                    transaction.execute(
                                            status -> {
                                                store.fenceCreation();
                                                jdbc.update(
                                                        "INSERT INTO videos (author_id, title, description) VALUES (1, 'pending', '')");
                                                long id =
                                                        jdbc.queryForObject(
                                                                "SELECT id FROM videos WHERE title = 'pending'",
                                                                Long.class);
                                                holding.countDown();
                                                waitFor(commit);
                                                return id;
                                            }));
            assertThat(holding.await(2, TimeUnit.SECONDS)).isTrue();
            var sealing = threads.submit(store::seal);
            try {
                assertThatThrownBy(() -> sealing.get(100, TimeUnit.MILLISECONDS))
                        .isInstanceOf(TimeoutException.class);
            } finally {
                commit.countDown();
            }
            long created = creator.get(5, TimeUnit.SECONDS);
            assertThat(created).isEqualTo(futureId);
            assertThat(queries.detail(created, 1L).id()).isEqualTo(created);
            assertThat(sealing.get(5, TimeUnit.SECONDS).upper()).isGreaterThanOrEqualTo(created);

            REDIS.stop();
            // Redis outage cannot block creation or turn an uncovered freshly created draft into an
            // existence denial.
            var offline = commands.create(1, "without redis", "", null);
            assertThat(queries.detail(offline.id(), 1L).id()).isEqualTo(offline.id());
        }
    }

    private static double admissionCount(io.micrometer.core.instrument.MeterRegistry meters) {
        return meters.find("kiravideo.video.bloom").counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count)
                .sum();
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("fixture wait expired");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
