package io.github.kiravideo.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

import io.github.kiravideo.KiraVideoApplication;
import io.github.kiravideo.infra.storage.ObjectStorage;
import io.github.kiravideo.video.PublicVideoSnapshot;
import io.github.kiravideo.video.VideoCommandService;
import io.github.kiravideo.video.VideoQueryService;
import io.github.kiravideo.video.VideoReadQueries;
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
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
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
    private static final String PUBLIC_PREFIX = "kiravideo:video:public:v3:";
    private static final List<String> PAGE_ENDPOINTS =
            List.of(
                    "",
                    "/playback",
                    "/hls/master.m3u8",
                    "/hls/high.m3u8",
                    "/subtitles",
                    "/ai",
                    "/cover");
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
        var viewerCookies = new CookieManager();
        try (var a = startCacheApi();
                var b = startCacheApi();
                var client = HttpClient.newHttpClient();
                var viewerClient = HttpClient.newBuilder().cookieHandler(viewerCookies).build();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var jdbc = a.getBean(JdbcTemplate.class);
            insertPageFixtures(jdbc);
            int firstPort = ((WebServerApplicationContext) a).getWebServer().getPort();
            int secondPort = ((WebServerApplicationContext) b).getWebServer().getPort();
            loginViewer(viewerClient, viewerCookies, secondPort, "page_viewer");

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

            // Initialize serializers on video 2. Video 1 stays completely cold.
            assertThat(get(client, firstPort, 2).statusCode()).isEqualTo(200);
            long l2DetailBefore = detailReads(cacheB);
            long l2CoverBefore = readCount(cacheB, "cover");
            long l2AiBefore = readCount(cacheB, "ai-metadata");
            assertPageOk(client, secondPort, 2, "warmup/", "generated:warmup/cover.jpg", false);
            long l2DetailDelta = detailReads(cacheB) - l2DetailBefore;
            long l2CoverDelta = readCount(cacheB, "cover") - l2CoverBefore;
            long l2AiDelta = readCount(cacheB, "ai-metadata") - l2AiBefore;
            assertThat(l2DetailDelta).as("L2 page visibility/catalog reads").isZero();
            assertThat(l2CoverDelta).as("L2 generated cover DB reads").isZero();
            assertThat(l2AiDelta).as("L2 ai-metadata reads").isZero();
            assertThat(
                            cacheB.get("kiravideo.video.l1")
                                    .tag("kind", "detail")
                                    .tag("outcome", "hit")
                                    .counter()
                                    .count())
                    .as("First pass on B: 1 L2 hit promotes L1, next 6 endpoints hit L1")
                    .isEqualTo(PAGE_ENDPOINTS.size() - 1);

            long l1DetailBefore = detailReads(cacheB);
            long l1CoverBefore = readCount(cacheB, "cover");
            long l1AiBefore = readCount(cacheB, "ai-metadata");
            assertPageOk(
                    viewerClient, secondPort, 2, "warmup/", "generated:warmup/cover.jpg", false);
            long l1DetailDelta = detailReads(cacheB) - l1DetailBefore;
            long l1CoverDelta = readCount(cacheB, "cover") - l1CoverBefore;
            long l1AiDelta = readCount(cacheB, "ai-metadata") - l1AiBefore;
            assertThat(l1DetailDelta).as("L1 signed-in non-author visibility reads").isZero();
            assertThat(l1CoverDelta).as("L1 generated cover DB reads").isZero();
            assertThat(l1AiDelta).as("L1 ai-metadata reads").isZero();
            assertThat(
                            cacheB.get("kiravideo.video.l1")
                                    .tag("kind", "detail")
                                    .tag("outcome", "hit")
                                    .counter()
                                    .count())
                    .as("Second pass on B: all 7 endpoints hit L1")
                    .isEqualTo(PAGE_ENDPOINTS.size() * 2L - 1);
            System.out.printf(
                    "Video 2 (no subtitles/custom cover) 7-endpoint hit: L2(visibility/catalog=%d, cover=%d, ai-metadata=%d) L1(visibility/catalog=%d, cover=%d, ai-metadata=%d)%n",
                    l2DetailDelta, l2CoverDelta, l2AiDelta, l1DetailDelta, l1CoverDelta, l1AiDelta);

            // Cold mixed burst across all 7 endpoints on both instances coalesces to 1 load.
            double beforeLoads = fullLoads(cacheA) + fullLoads(cacheB);
            long coldReads = detailReads(cacheA) + detailReads(cacheB);
            var redis = a.getBean(StringRedisTemplate.class);
            assertThat(redis.hasKey(PUBLIC_PREFIX + 1)).isFalse();
            var ready = new CountDownLatch(24);
            var gate = new CountDownLatch(1);
            var responses = new ArrayList<Future<HttpResponse<String>>>();
            for (int i = 0; i < 24; i++) {
                int port = i % 2 == 0 ? firstPort : secondPort;
                String suffix = PAGE_ENDPOINTS.get(i % PAGE_ENDPOINTS.size());
                responses.add(
                        pool.submit(
                                () -> {
                                    ready.countDown();
                                    gate.await();
                                    return getPath(client, port, 1 + suffix);
                                }));
            }
            try {
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                gate.countDown();
            }
            for (var response : responses) {
                var result = response.get(10, TimeUnit.SECONDS);
                assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
            }
            double burstLoads = fullLoads(cacheA) + fullLoads(cacheB) - beforeLoads;
            long burstVisibility = detailReads(cacheA) + detailReads(cacheB) - coldReads;
            assertThat(burstLoads).isEqualTo(1);
            assertThat(burstVisibility).isEqualTo(1);
            assertThat(redis.opsForValue().get(PUBLIC_PREFIX + 1)).isNotBlank();

            // Full 7-endpoint warm reads on video 1 (with subtitle track & summary, generated
            // cover).
            long v1GuestVis = detailReads(cacheB);
            long v1GuestCover = readCount(cacheB, "cover");
            long v1GuestAi = readCount(cacheB, "ai-metadata");
            assertPageOk(client, secondPort, 1, "test/", "generated:test/cover.jpg", true);
            long v1GuestVisDelta = detailReads(cacheB) - v1GuestVis;
            long v1GuestCoverDelta = readCount(cacheB, "cover") - v1GuestCover;
            long v1GuestAiDelta = readCount(cacheB, "ai-metadata") - v1GuestAi;
            assertThat(v1GuestVisDelta).isZero();
            assertThat(v1GuestCoverDelta).isZero();
            assertThat(v1GuestAiDelta).isEqualTo(2);

            long v1ViewerVis = detailReads(cacheB);
            long v1ViewerCover = readCount(cacheB, "cover");
            long v1ViewerAi = readCount(cacheB, "ai-metadata");
            assertPageOk(viewerClient, secondPort, 1, "test/", "generated:test/cover.jpg", true);
            long v1ViewerVisDelta = detailReads(cacheB) - v1ViewerVis;
            long v1ViewerCoverDelta = readCount(cacheB, "cover") - v1ViewerCover;
            long v1ViewerAiDelta = readCount(cacheB, "ai-metadata") - v1ViewerAi;
            assertThat(v1ViewerVisDelta).isZero();
            assertThat(v1ViewerCoverDelta).isZero();
            assertThat(v1ViewerAiDelta).isEqualTo(2);

            // SSE stays real-time and incurs its own visibility + status queries.
            long sseVis = detailReads(cacheB);
            long sseTask = readCount(cacheB, "task-status");
            var sse =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + secondPort
                                                            + "/api/videos/1/events"))
                                    .timeout(Duration.ofSeconds(8))
                                    .build(),
                            HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = sse.body()) {
                assertThat(sse.statusCode()).isEqualTo(200);
            }
            long sseVisDelta = detailReads(cacheB) - sseVis;
            long sseTaskDelta = readCount(cacheB, "task-status") - sseTask;
            assertThat(sseVisDelta).isEqualTo(1);

            // Custom cover video 4: 0 visibility reads, 1 live cover join read on cache hit.
            assertThat(get(client, firstPort, 4).statusCode()).isEqualTo(200);
            long v4Vis = detailReads(cacheB);
            long v4Cover = readCount(cacheB, "cover");
            long v4Ai = readCount(cacheB, "ai-metadata");
            assertPageOk(client, secondPort, 4, "custom/", "custom-v1", false);
            long v4VisDelta = detailReads(cacheB) - v4Vis;
            long v4CoverDelta = readCount(cacheB, "cover") - v4Cover;
            long v4AiDelta = readCount(cacheB, "ai-metadata") - v4Ai;
            assertThat(v4VisDelta).isZero();
            assertThat(v4CoverDelta).isEqualTo(1);
            assertThat(v4AiDelta).isZero();

            System.out.printf(
                    "Video 1 cold mixed burst(24 reqs, 7 endpoints, A+B): loads=%.0f visibility=%d | guest(vis=%d, cover=%d, ai-metadata=%d) | signed-in(vis=%d, cover=%d, ai-metadata=%d) | SSE(vis=%d, task-status=%d) | Video 4 custom-cover hit(vis=%d, cover=%d, ai-metadata=%d)%n",
                    burstLoads,
                    burstVisibility,
                    v1GuestVisDelta,
                    v1GuestCoverDelta,
                    v1GuestAiDelta,
                    v1ViewerVisDelta,
                    v1ViewerCoverDelta,
                    v1ViewerAiDelta,
                    sseVisDelta,
                    sseTaskDelta,
                    v4VisDelta,
                    v4CoverDelta,
                    v4AiDelta);

            var commands = a.getBean(VideoCommandService.class);
            var queries = b.getBean(VideoQueryService.class);
            assertThat(queries.detail(3, 2L).title()).isEqualTo("original");
            commands.edit(3, 1, "revised", "");
            assertThat(queries.detail(3, 1L).title()).isEqualTo("revised");
            assertThat(queries.detail(3, 2L).title()).isEqualTo("original");

            // Capture fresh controlled snapshots right before unpublish/delete so the 5s window
            // starts here rather than back during warmup/login/cold-burst/SSE.
            var stale1 = freshSnapshot(a, 1);
            var stale2 = freshSnapshot(a, 2);
            var stale4 = freshSnapshot(a, 4);

            commands.changePublication(1, 1, false);
            commands.edit(1, 1, "private draft", "secret");
            // Simulate a draft custom cover row added after unpublishing video 1.
            jdbc.update(
                    "INSERT INTO video_custom_covers (video_id, jpeg) VALUES (1, ?)",
                    (Object) "draft-cover-secret".getBytes(StandardCharsets.UTF_8));
            commands.delete(2, 1);
            commands.changePublication(4, 1, false);
            jdbc.update(
                    "UPDATE video_custom_covers SET jpeg = ? WHERE video_id = 4",
                    (Object) "custom-v2-secret".getBytes(StandardCharsets.UTF_8));

            // A evicts L1 after commit. Simulate the outbox consumer deleting the Redis keys.
            redis.delete(List.of(PUBLIC_PREFIX + 1, PUBLIC_PREFIX + 2, PUBLIC_PREFIX + 4));
            assertThat(redis.hasKey(PUBLIC_PREFIX + 1)).isFalse();
            assertThat(redis.hasKey(PUBLIC_PREFIX + 2)).isFalse();
            assertThat(redis.hasKey(PUBLIC_PREFIX + 4)).isFalse();
            assertThat(get(client, firstPort, 1).statusCode()).isEqualTo(404);
            assertThat(get(client, firstPort, 4).statusCode()).isEqualTo(404);

            // Reinsert old public snapshots with a 1-minute Redis TTL (simulating stale/late fill).
            redis.opsForValue().set(PUBLIC_PREFIX + 1, stale1, Duration.ofMinutes(1));
            redis.opsForValue().set(PUBLIC_PREFIX + 2, stale2, Duration.ofMinutes(1));
            redis.opsForValue().set(PUBLIC_PREFIX + 4, stale4, Duration.ofMinutes(1));

            // During the shared 5s deadline, previously public snapshot still serves all 7
            // endpoints for video 1 (including newly signed 15-min HLS segment links), while
            // never exposing draft title, description, or newly added custom cover.
            var old = get(client, firstPort, 1);
            assertThat(old.statusCode()).isEqualTo(200);
            assertThat(old.body())
                    .contains("public fixture")
                    .doesNotContain("private draft", "secret");
            assertPageOk(client, firstPort, 1, "test/", "generated:test/cover.jpg", true);
            assertPageOk(client, secondPort, 2, "warmup/", "generated:warmup/cover.jpg", false);
            assertThat(queries.detail(1, 1L).title()).isEqualTo("private draft");
            assertThatThrownBy(() -> queries.detail(2, 1L))
                    .isInstanceOfSatisfying(
                            ResponseStatusException.class,
                            ex -> assertThat(ex.getStatusCode().value()).isEqualTo(404));

            // Custom cover video 4 rejects /cover immediately even while stale /detail is fresh.
            assertThat(get(client, firstPort, 4).statusCode()).isEqualTo(200);
            assertThat(getPath(client, firstPort, "4/cover").statusCode()).isEqualTo(404);

            // SSE and online questions remain strictly real-time and reject immediately.
            for (int id : List.of(1, 2, 4)) {
                assertThat(getPath(client, secondPort, id + "/events").statusCode())
                        .as("video %d/events", id)
                        .isEqualTo(404);
                assertThatThrownBy(() -> b.getBean(VideoAiService.class).question(id, 2L, "what?"))
                        .isInstanceOfSatisfying(
                                ResponseStatusException.class,
                                ex -> assertThat(ex.getStatusCode().value()).isEqualTo(404));
            }
            assertModelCalls(a, b, 0);

            // After the 5s absolute deadline, stale Redis entries are ignored and all 7 reject.
            await().atMost(Duration.ofSeconds(7))
                    .untilAsserted(
                            () -> {
                                for (int id : List.of(1, 2, 4)) {
                                    for (String suffix : PAGE_ENDPOINTS) {
                                        assertThat(
                                                        getPath(client, secondPort, id + suffix)
                                                                .statusCode())
                                                .as("expired video %d%s", id, suffix)
                                                .isEqualTo(404);
                                    }
                                }
                                assertThat(queries.detail(3, 2L).title()).isEqualTo("revised");
                            });
            assertThat(queries.detail(1, 1L).title()).isEqualTo("private draft");
            assertThat(redis.opsForValue().get(PUBLIC_PREFIX + 1)).isEqualTo(stale1);
            assertThat(redis.opsForValue().get(PUBLIC_PREFIX + 2)).isEqualTo(stale2);
            assertThat(redis.opsForValue().get(PUBLIC_PREFIX + 4)).isEqualTo(stale4);
            long deniedReads = detailReads(cacheB);
            assertThatThrownBy(() -> queries.detail(1, 2L))
                    .isInstanceOfSatisfying(
                            ResponseStatusException.class,
                            ex -> assertThat(ex.getStatusCode().value()).isEqualTo(404));
            assertThat(detailReads(cacheB) - deniedReads).isEqualTo(1);

            // Dedicated video 5 verifies active Redis deletion propagates to B as soon as L1
            // expires (<= 2s), well before the 5s snapshot deadline.
            jdbc.update(
                    """
                    INSERT INTO videos (
                        id, author_id, title, description, status, hls_prefix, generated_cover_ready
                    ) VALUES (5, 1, 'invalidate me', '', 'PUBLISHED', 'inv/', TRUE)
                    """);
            assertThat(get(client, firstPort, 5).statusCode()).isEqualTo(200);
            assertThat(get(client, secondPort, 5).statusCode()).isEqualTo(200);
            commands.changePublication(5, 1, false);
            redis.delete(PUBLIC_PREFIX + 5);
            assertThat(get(client, firstPort, 5).statusCode()).isEqualTo(404);
            await().atMost(Duration.ofSeconds(3))
                    .untilAsserted(
                            () ->
                                    assertThat(get(client, secondPort, 5).statusCode())
                                            .isEqualTo(404));

            // Redis outage fallback: all 7 endpoints still work after republishing video 1.
            jdbc.update("DELETE FROM video_custom_covers WHERE video_id = 1");
            redisContainer.stop();
            commands.changePublication(1, 1, true);
            assertThat(get(client, firstPort, 1).body()).contains("private draft");
            assertPageOk(client, firstPort, 1, "test/", "generated:test/cover.jpg", true);
        }

        // Feature flag OFF: all 7 endpoints read live from DB, draft denied in 1 read.
        try (var noCache = startNoCacheApi();
                var client = HttpClient.newHttpClient()) {
            int port = ((WebServerApplicationContext) noCache).getWebServer().getPort();
            var meters = noCache.getBean(MeterRegistry.class);
            long beforeVis = detailReads(meters);
            assertPageOk(client, port, 1, "test/", "generated:test/cover.jpg", true);
            assertThat(detailReads(meters) - beforeVis).isEqualTo(PAGE_ENDPOINTS.size());
            long draftBefore = detailReads(meters);
            assertThat(get(client, port, 4).statusCode()).isEqualTo(404);
            assertThat(detailReads(meters) - draftBefore).isEqualTo(1);
            System.out.printf(
                    "video-cache=false: 7 endpoints visibility=%d, non-author draft visibility=%d%n",
                    PAGE_ENDPOINTS.size(), detailReads(meters) - draftBefore);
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

    private static long detailReads(MeterRegistry registry) {
        return registry.find("kiravideo.database.read").timers().stream()
                .filter(
                        timer ->
                                List.of("catalog", "visibility")
                                        .contains(timer.getId().getTag("kind")))
                .mapToLong(io.micrometer.core.instrument.Timer::count)
                .sum();
    }

    private static long readCount(MeterRegistry registry, String kind) {
        return registry.find("kiravideo.database.read").timers().stream()
                .filter(timer -> kind.equals(timer.getId().getTag("kind")))
                .mapToLong(io.micrometer.core.instrument.Timer::count)
                .sum();
    }

    private void assertPageOk(
            HttpClient client,
            int port,
            long id,
            String prefix,
            String expectedCover,
            boolean expectReadyAi)
            throws Exception {
        var detail = get(client, port, id);
        assertThat(detail.statusCode()).isEqualTo(200);
        assertThat(detail.body())
                .doesNotContain(
                        "hlsPrefix",
                        "sourceUploadId",
                        "currentSubtitleTrackId",
                        "generatedCoverReady",
                        "hasCustomCover");
        var playback = getPath(client, port, id + "/playback");
        assertThat(playback.statusCode()).isEqualTo(200);
        assertThat(playback.body()).contains("/api/videos/" + id + "/hls/master.m3u8");
        var master = getPath(client, port, id + "/hls/master.m3u8");
        assertThat(master.statusCode()).isEqualTo(200);
        assertThat(master.body()).contains("high.m3u8");
        var variant = getPath(client, port, id + "/hls/high.m3u8");
        assertThat(variant.statusCode()).isEqualTo(200);
        assertThat(variant.body()).contains(prefix + "high-00001.ts?ttl=900");
        var subtitles = getPath(client, port, id + "/subtitles");
        assertThat(subtitles.statusCode()).isEqualTo(200);
        var summary = getPath(client, port, id + "/ai");
        assertThat(summary.statusCode()).isEqualTo(200);
        if (expectReadyAi) {
            assertThat(subtitles.body()).contains("\"READY\"", "fixture line");
            assertThat(summary.body())
                    .contains("\"READY\"", "fixture summary", "\"questionsReady\":true");
        }
        var cover = getPath(client, port, id + "/cover");
        assertThat(cover.statusCode()).isEqualTo(200);
        assertThat(cover.body()).isEqualTo(expectedCover);
    }

    private void loginViewer(HttpClient client, CookieManager cookies, int port, String username)
            throws Exception {
        String base = "http://127.0.0.1:" + port;
        assertThat(
                        client.send(
                                        HttpRequest.newBuilder(URI.create(base + "/api/auth/me"))
                                                .timeout(Duration.ofSeconds(8))
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .statusCode())
                .isEqualTo(200);
        String csrf =
                cookies.getCookieStore().getCookies().stream()
                        .filter(cookie -> cookie.getName().equals("XSRF-TOKEN"))
                        .map(HttpCookie::getValue)
                        .findFirst()
                        .orElseThrow();
        String body = "{\"username\":\"" + username + "\",\"password\":\"test-password-2026\"}";
        assertThat(
                        client.send(
                                        HttpRequest.newBuilder(
                                                        URI.create(base + "/api/auth/register"))
                                                .header("Content-Type", "application/json")
                                                .header("X-XSRF-TOKEN", csrf)
                                                .POST(HttpRequest.BodyPublishers.ofString(body))
                                                .timeout(Duration.ofSeconds(8))
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .statusCode())
                .isEqualTo(201);
        assertThat(
                        client.send(
                                        HttpRequest.newBuilder(URI.create(base + "/api/auth/me"))
                                                .timeout(Duration.ofSeconds(8))
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .statusCode())
                .isEqualTo(200);
        csrf =
                cookies.getCookieStore().getCookies().stream()
                        .filter(cookie -> cookie.getName().equals("XSRF-TOKEN"))
                        .map(HttpCookie::getValue)
                        .findFirst()
                        .orElseThrow();
        assertThat(
                        client.send(
                                        HttpRequest.newBuilder(URI.create(base + "/api/auth/login"))
                                                .header("Content-Type", "application/json")
                                                .header("X-XSRF-TOKEN", csrf)
                                                .POST(HttpRequest.BodyPublishers.ofString(body))
                                                .timeout(Duration.ofSeconds(8))
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .statusCode())
                .isEqualTo(200);
    }

    private static String freshSnapshot(ConfigurableApplicationContext app, long id) {
        var row =
                (VideoReadQueries.SnapshotLookup.PublishedRow)
                        app.getBean(VideoReadQueries.class)
                                .publicSnapshot(id, true, true)
                                .orElseThrow();
        return app.getBean(JsonMapper.class)
                .writeValueAsString(
                        new StaleDetail(row.snapshot(), Clock.systemUTC().millis() + 5_000L));
    }

    private record StaleDetail(PublicVideoSnapshot snapshot, long expiresAtMillis) {}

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

    private void insertPageFixtures(JdbcTemplate jdbc) {
        jdbc.update(
                "INSERT INTO users (id, username, password_hash) VALUES (1, 'test_owner', 'test')");
        jdbc.update(
                """
                INSERT INTO videos (
                    id, author_id, title, description, status, source_upload_id,
                    hls_prefix, generated_cover_ready, subtitle_state
                ) VALUES
                    (1, 1, 'public fixture', '', 'PUBLISHED', 1, 'test/', TRUE, 'READY'),
                    (2, 1, 'warmup', '', 'PUBLISHED', NULL, 'warmup/', TRUE, 'PENDING'),
                    (3, 1, 'original', '', 'PUBLISHED', NULL, 'edit/', TRUE, 'PENDING'),
                    (4, 1, 'custom fixture', '', 'PUBLISHED', NULL, 'custom/', TRUE, 'PENDING')
                """);
        jdbc.update(
                "INSERT INTO processing_tasks (id, video_id, task_type, input_version) VALUES (1, 1, 'TRANSCRIBE', 1)");
        jdbc.update(
                "INSERT INTO video_subtitle_tracks (id, video_id, source_task_id, index_version) VALUES (1, 1, 1, 'stub')");
        jdbc.update(
                "INSERT INTO video_subtitle_segments VALUES (1, 1, 0, 'fixture line', 0, 1000)");
        jdbc.update("INSERT INTO video_ai_summary VALUES (1, 'fixture summary', '[]')");
        jdbc.update("UPDATE videos SET current_subtitle_track_id = 1 WHERE id = 1");
        jdbc.update(
                "INSERT INTO video_custom_covers (video_id, jpeg) VALUES (4, ?)",
                (Object) "custom-v1".getBytes(StandardCharsets.UTF_8));
    }

    private ConfigurableApplicationContext startCacheApi() {
        return start(
                "--spring.profiles.active=api,upload-progress,video-cache",
                "--server.shutdown=immediate",
                "--spring.datasource.hikari.minimum-idle=10");
    }

    private ConfigurableApplicationContext startNoCacheApi() {
        return new SpringApplication(KiraVideoApplication.class, ModelFixtures.class)
                .run(
                        "--spring.profiles.active=api",
                        "--server.port=0",
                        "--server.shutdown=immediate",
                        "--kiravideo.features.video-cache=false",
                        "--kiravideo.features.redis-session=false",
                        "--kiravideo.tasks.messaging-enabled=false",
                        "--kiravideo.upload.recovery-enabled=false",
                        "--spring.datasource.hikari.minimum-idle=4",
                        "--spring.datasource.url=" + mysql.getJdbcUrl(),
                        "--spring.datasource.username=" + mysql.getUsername(),
                        "--spring.datasource.password=" + mysql.getPassword());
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

        @Bean
        @Primary
        ObjectStorage storage() {
            var storage = mock(ObjectStorage.class);
            when(storage.open(any()))
                    .thenAnswer(
                            invocation -> {
                                String key = invocation.getArgument(0);
                                String body =
                                        key.endsWith("master.m3u8")
                                                ? "#EXTM3U\nhigh.m3u8\n"
                                                : key.endsWith("high.m3u8")
                                                        ? "#EXTM3U\nhigh-00001.ts\n"
                                                        : "generated:" + key;
                                return new ByteArrayInputStream(
                                        body.getBytes(StandardCharsets.UTF_8));
                            });
            when(storage.signDownload(any(), any(Duration.class)))
                    .thenAnswer(
                            invocation -> {
                                String key = invocation.getArgument(0);
                                Duration ttl = invocation.getArgument(1);
                                return URI.create(
                                        "http://storage.local/" + key + "?ttl=" + ttl.toSeconds());
                            });
            return storage;
        }
    }

    private HttpResponse<String> get(HttpClient client, int port, long id) throws Exception {
        return getPath(client, port, Long.toString(id));
    }

    private HttpResponse<String> getPath(HttpClient client, int port, String path)
            throws Exception {
        return client.send(
                HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + port + "/api/videos/" + path))
                        .timeout(Duration.ofSeconds(8))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
