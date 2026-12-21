package io.github.kiravideo.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

import io.github.kiravideo.KiraVideoApplication;
import io.micrometer.core.instrument.MeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

@Testcontainers(disabledWithoutDocker = true)
class RedisOptimizationIntegrationTest {
    private static final String RATE_KEY = "kiravideo:ai:question-rate:global";
    private static final String BUSY = "问答服务繁忙，请稍后重试";
    private static final String EXHAUSTED = "本小时的提问次数已用完";

    @Container final MySQLContainer mysql = new MySQLContainer("mysql:8.4.13");

    @Container
    final GenericContainer<?> redisContainer =
            new GenericContainer<>(
                            "redis:7.4.10-alpine@sha256:e7723ff73d963f5cc6d9c4643ea3d989527a402a319239054e9472a7fb9219a2")
                    .withExposedPorts(6379)
                    .withCommand("redis-server", "--requirepass", "test-only");

    @Test
    void coalescesHotReadsAcrossInstances() throws Exception {
        try (var a = startCacheApi();
                var b = startCacheApi();
                var client = HttpClient.newHttpClient();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var jdbc = a.getBean(JdbcTemplate.class);
            insertPublishedVideo(jdbc);
            int firstPort = ((WebServerApplicationContext) a).getWebServer().getPort();
            int secondPort = ((WebServerApplicationContext) b).getWebServer().getPort();
            assertThat(get(client, firstPort, 9999).statusCode()).isEqualTo(404);
            assertThat(get(client, secondPort, 9999).statusCode()).isEqualTo(404);
            var cacheA = a.getBean(MeterRegistry.class);
            var cacheB = b.getBean(MeterRegistry.class);
            assertThat(
                            cacheB.get("kiravideo.video.public.cache")
                                    .tag("outcome", "negative")
                                    .counter()
                                    .count())
                    .isEqualTo(1);
            assertThat(fullLoads(cacheA) + fullLoads(cacheB)).isZero();

            // Initialize the detail serializers on a different video. Video 1 stays cold.
            jdbc.update(
                    """
                    INSERT INTO videos (id, author_id, title, description, status, hls_prefix)
                    VALUES (2, 1, 'warmup', '', 'PUBLISHED', 'warmup/')
                    """);
            assertThat(get(client, firstPort, 2).statusCode()).isEqualTo(200);
            assertThat(get(client, secondPort, 2).statusCode()).isEqualTo(200);
            double before = fullLoads(cacheA) + fullLoads(cacheB);
            var redis = a.getBean(StringRedisTemplate.class);
            assertThat(redis.hasKey("kiravideo:video:public:1")).isFalse();
            var gate = new CountDownLatch(1);
            var responses = new ArrayList<Future<HttpResponse<String>>>();
            for (int i = 0; i < 24; i++) {
                int port = i % 2 == 0 ? firstPort : secondPort;
                responses.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    return get(client, port, 1);
                                }));
            }
            gate.countDown();
            for (var response : responses) {
                var result = response.get(10, TimeUnit.SECONDS);
                assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
            }
            assertThat(fullLoads(cacheA) + fullLoads(cacheB) - before).isEqualTo(1);
            assertThat(redis.opsForValue().get("kiravideo:video:public:1")).isNotBlank();
            // Keep Redis deliberately stale, as if a delayed reader had just repopulated it.
            jdbc.update("UPDATE videos SET status = 'DRAFT' WHERE id = 1");
            assertThat(get(client, secondPort, 1).statusCode()).isEqualTo(404);

            redisContainer.stop();
            jdbc.update("UPDATE videos SET status = 'PUBLISHED' WHERE id = 1");
            assertThat(get(client, firstPort, 1).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void sharesOneQuestionBucketAcrossUsersAndInstancesAndFallsBackToHourlyQuotas()
            throws Exception {
        try (var a = startQuestionApi();
                var b = startQuestionApi();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var jdbc = a.getBean(JdbcTemplate.class);
            insertPublishedVideo(jdbc);
            int firstPort = ((WebServerApplicationContext) a).getWebServer().getPort();
            int secondPort = ((WebServerApplicationContext) b).getWebServer().getPort();
            var redis = a.getBean(StringRedisTemplate.class);
            jdbc.update(
                    "INSERT INTO processing_tasks (id, video_id, task_type, input_version) VALUES (1, 1, 'TRANSCRIBE', 1)");
            jdbc.update(
                    "INSERT INTO video_subtitle_tracks (id, video_id, source_task_id, index_version) VALUES (1, 1, 1, 'stub')");
            jdbc.update("INSERT INTO video_subtitle_segments VALUES (1, 1, 0, 'test', 0, 1000)");
            jdbc.update("UPDATE videos SET current_subtitle_track_id = 1 WHERE id = 1");
            try (var alice = new QuestionClient(firstPort, "/api/videos/1");
                    var bob = new QuestionClient(secondPort, "/api/videos/1");
                    var bobOnFirst = new QuestionClient(firstPort, "/api/videos/1")) {
                long aliceId = alice.registerAndLogin("question_alice");
                long bobId = bob.registerAndLogin("question_bob");
                assertThat(bobOnFirst.login("question_bob")).isEqualTo(bobId);
                jdbc.update(
                        """
                        INSERT INTO video_question_quota VALUES
                        (?, FLOOR(UNIX_TIMESTAMP() / 3600), 1), (?, FLOOR(UNIX_TIMESTAMP() / 3600), 1)
                        """,
                        aliceId,
                        bobId);

                var accepted = burst(pool, alice, bob, 32, BUSY);
                assertThat(accepted[0] + accepted[1]).isEqualTo(6);
                assertThat(used(jdbc, aliceId)).isEqualTo(1 + accepted[0]);
                assertThat(used(jdbc, bobId)).isEqualTo(1 + accepted[1]);
                assertModelCalls(a, b, 6);
                assertThat(redis.getExpire(RATE_KEY)).isBetween(1L, 180L);
                System.out.printf(
                        "Global question bucket: 32 HTTP requests, admitted A=%d B=%d, 26 busy.%n",
                        accepted[0], accepted[1]);

                // The global rejection takes precedence even when Alice is also out of quota.
                jdbc.update(
                        "UPDATE video_question_quota SET used_count = 8 WHERE user_id = ?",
                        aliceId);
                assertRejected(alice.question("what?"), BUSY);

                verifyBucketState(redis, b.getBean(StringRedisTemplate.class));
                redis.delete(RATE_KEY);
                assertRejected(alice.question("what?"), EXHAUSTED);
                assertThat(bob.question("what?").statusCode()).isEqualTo(200);
                assertThat(used(jdbc, aliceId)).isEqualTo(8);
                assertThat(used(jdbc, bobId)).isEqualTo(2 + accepted[1]);
                assertModelCalls(a, b, 7);

                jdbc.update(
                        "UPDATE video_question_quota SET used_count = 7 WHERE user_id = ?", bobId);
                redisContainer.stop();
                assertRejected(alice.question("what?"), EXHAUSTED);
                var finalSlot = burst(pool, bobOnFirst, bob, 6, EXHAUSTED);
                assertThat(finalSlot[0] + finalSlot[1]).isEqualTo(1);
                assertThat(used(jdbc, aliceId)).isEqualTo(8);
                assertThat(used(jdbc, bobId)).isEqualTo(8);
                assertModelCalls(a, b, 8);
                System.out.println(
                        "Redis offline: 6 HTTP requests for one remaining slot, 1 admitted, 5 exhausted.");
            }
        }
    }

    private int[] burst(
            ExecutorService pool,
            QuestionClient first,
            QuestionClient second,
            int count,
            String rejection)
            throws Exception {
        var ready = new CountDownLatch(count);
        var gate = new CountDownLatch(1);
        var results = new ArrayList<Future<HttpResponse<String>>>();
        for (int i = 0; i < count; i++) {
            var client = i % 2 == 0 ? first : second;
            results.add(
                    pool.submit(
                            () -> {
                                ready.countDown();
                                gate.await();
                                return client.question("what?");
                            }));
        }
        try {
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            gate.countDown();
        }
        int[] accepted = new int[2];
        for (int i = 0; i < count; i++) {
            var result = results.get(i).get(20, TimeUnit.SECONDS);
            if (result.statusCode() == 200) {
                accepted[i % 2]++;
            } else {
                assertRejected(result, rejection);
            }
        }
        return accepted;
    }

    private void assertRejected(HttpResponse<String> result, String reason) {
        assertThat(result.statusCode()).as(result.body()).isEqualTo(429);
        assertThat(result.body()).contains(reason);
    }

    private void verifyBucketState(StringRedisTemplate redis, StringRedisTemplate other) {
        redis.delete(RATE_KEY);
        var refill = new RedisQuestionRateLimit(redis, 2, 1000);
        var peer = new RedisQuestionRateLimit(other, 2, 1000);
        assertThat(refill.allow()).isTrue();
        assertThat(refill.allow()).isTrue();
        assertThat(peer.allow()).isFalse();
        await().atMost(Duration.ofSeconds(4)).until(peer::allow);

        // A future timestamp covers clock rollback and prevents refill during these assertions.
        long timestamp = System.currentTimeMillis() + Duration.ofMinutes(2).toMillis();
        redis.opsForValue().set(RATE_KEY, timestamp + ":1000", Duration.ofSeconds(30));
        assertThat(refill.allow()).isTrue();
        assertThat(peer.allow()).isFalse();
        assertThat(redis.opsForValue().get(RATE_KEY)).isEqualTo(timestamp + ":0");
        assertThat(redis.getExpire(RATE_KEY, TimeUnit.MILLISECONDS)).isBetween(1L, 2000L);

        redis.opsForValue().set(RATE_KEY, "invalid", Duration.ofSeconds(30));
        assertThat(peer.allow()).isFalse();
        assertThat(redis.opsForValue().get(RATE_KEY)).isEqualTo("invalid");
    }

    private static double fullLoads(MeterRegistry registry) {
        return registry
                .find("kiravideo.video.public.cache")
                .tag("outcome", "load")
                .counters()
                .stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count)
                .sum();
    }

    private int used(JdbcTemplate jdbc, long userId) {
        return jdbc.queryForObject(
                "SELECT used_count FROM video_question_quota WHERE user_id = ?",
                Integer.class,
                userId);
    }

    private void assertModelCalls(
            ConfigurableApplicationContext a, ConfigurableApplicationContext b, long expected) {
        for (String operation : List.of("embed", "answer")) {
            assertThat(modelCalls(a, operation) + modelCalls(b, operation))
                    .as(operation)
                    .isEqualTo(expected);
        }
    }

    private long modelCalls(ConfigurableApplicationContext app, String operation) {
        return mockingDetails(app.getBean(SubtitleModels.class)).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals(operation))
                .count();
    }

    private void insertPublishedVideo(JdbcTemplate jdbc) {
        jdbc.update(
                "INSERT INTO users (id, username, password_hash) VALUES (1, 'test_owner', 'test')");
        jdbc.update(
                """
                INSERT INTO videos (id, author_id, title, description, status, hls_prefix)
                VALUES (1, 1, 'public fixture', '', 'PUBLISHED', 'test/')
                """);
    }

    private ConfigurableApplicationContext startCacheApi() {
        return start(
                "--spring.profiles.active=api,upload-progress,video-cache",
                "--spring.datasource.hikari.minimum-idle=10");
    }

    private ConfigurableApplicationContext startQuestionApi() {
        return start(
                "--spring.profiles.active=api,question-rate-limit",
                "--kiravideo.features.redis-session=false",
                // Isolate question admission from the independent SQL concurrency budget.
                "--kiravideo.database.read-concurrency=16",
                "--spring.datasource.hikari.maximum-pool-size=20",
                "--spring.datasource.hikari.minimum-idle=16",
                // Keep the quota window stable even when the test crosses an hour boundary.
                "--spring.datasource.hikari.connection-init-sql=SET timestamp = 1800000000",
                "--kiravideo.ai.hourly-question-limit=8",
                // Keep the bucket smaller than the burst and isolate it from refill.
                "--kiravideo.ai.question-rate.capacity=6",
                "--kiravideo.ai.question-rate.refill-ms=30000");
    }

    private ConfigurableApplicationContext start(String... options) {
        var args = new ArrayList<>(List.of(options));
        args.addAll(
                List.of(
                        "--server.port=0",
                        "--kiravideo.tasks.messaging-enabled=false",
                        "--kiravideo.upload.recovery-enabled=false",
                        "--spring.datasource.url=" + mysql.getJdbcUrl(),
                        "--spring.datasource.username=" + mysql.getUsername(),
                        "--spring.datasource.password=" + mysql.getPassword(),
                        "--spring.data.redis.host=" + redisContainer.getHost(),
                        "--spring.data.redis.port=" + redisContainer.getMappedPort(6379),
                        "--spring.data.redis.password=test-only"));
        return new SpringApplication(KiraVideoApplication.class, ModelFixtures.class)
                .run(args.toArray(String[]::new));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ModelFixtures {
        @Bean
        @Primary
        SubtitleModels model() {
            var model = mock(SubtitleModels.class);
            when(model.chatAvailable()).thenReturn(true);
            when(model.embeddingAvailable()).thenReturn(true);
            when(model.embed("what?")).thenReturn(new float[] {1});
            when(model.answer(eq("what?"), anyList()))
                    .thenReturn(new SubtitleModels.ProposedAnswer("test", List.of(1L)));
            return model;
        }

        @Bean
        @Primary
        QdrantSubtitleIndex index() {
            var index = mock(QdrantSubtitleIndex.class);
            when(index.search(eq(1L), eq("stub"), eq("what?"), any(float[].class)))
                    .thenReturn(List.of(1L));
            return index;
        }
    }

    private HttpResponse<String> get(HttpClient client, int port, long id) throws Exception {
        return client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/videos/" + id))
                        .timeout(Duration.ofSeconds(8))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
