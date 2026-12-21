package io.github.kiravideo.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.github.kiravideo.KiraVideoApplication;
import io.github.kiravideo.infra.storage.ObjectStorage;
import io.github.kiravideo.media.MediaTools;
import io.github.kiravideo.task.ProcessingTasks;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@Testcontainers(disabledWithoutDocker = true)
class AiWorkflowIntegrationTest {

    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4.3.7-management");

    @Container
    static final GenericContainer<?> QDRANT =
            new GenericContainer<>("qdrant/qdrant:v1.20.0")
                    .withExposedPorts(6333)
                    .waitingFor(Wait.forHttp("/readyz").forStatusCode(200));

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String VIDEO = "/api/videos/101";

    @Test
    void processesTimestampedSubtitlesAndRestrictsQuestionEvidenceToCurrentVisibleVideo()
            throws Exception {
        try (var provider = new ProviderStub();
                var api =
                        SpringApplication.run(
                                KiraVideoApplication.class, arguments("api", provider));
                var worker =
                        SpringApplication.run(
                                new Class<?>[] {KiraVideoApplication.class, WorkerFixtures.class},
                                arguments("worker", provider));
                var browser =
                        new QuestionClient(
                                ((WebServerApplicationContext) api).getWebServer().getPort(),
                                VIDEO)) {
            var jdbc = api.getBean(JdbcTemplate.class);
            jdbc.update(
                    "INSERT INTO users (id, username, password_hash) VALUES (101, 'video-author', 'unused')");
            jdbc.update(
                    """
                    INSERT INTO videos (id, author_id, title, description, status, source_upload_id, source_object_key)
                    VALUES (101, 101, 'Java', '', 'PUBLISHED', 301, 'speech'),
                           (102, 101, 'Silent', '', 'PUBLISHED', 302, 'silent')
                    """);
            browser.registerAndLogin("question_viewer");
            assertThat(browser.question("什么是线程池？").statusCode()).isEqualTo(409);
            jdbc.update(
                    """
                    INSERT INTO processing_tasks (video_id, task_type, input_version)
                    VALUES (101, 'TRANSCRIBE', 301), (102, 'TRANSCRIBE', 302)
                    """);
            await().atMost(Duration.ofSeconds(40))
                    .untilAsserted(
                            () ->
                                    assertThat(
                                                    jdbc.queryForList(
                                                            """
                            SELECT CONCAT(task_type, ':', execution_status) FROM processing_tasks ORDER BY id
                            """,
                                                            String.class))
                                            .containsExactlyInAnyOrder(
                                                    "TRANSCRIBE:SUCCEEDED",
                                                    "TRANSCRIBE:SUCCEEDED",
                                                    "SUMMARIZE:SUCCEEDED",
                                                    "INDEX_SUBTITLES:SUCCEEDED"));

            assertThat(provider.multipartVerified.get()).isTrue();
            assertThat(provider.transcriptionCalls).hasSize(3);
            long firstDelay =
                    Duration.ofNanos(
                                    provider.transcriptionCalls.get(1)
                                            - provider.transcriptionCalls.get(0))
                            .toMillis();
            long secondDelay =
                    Duration.ofNanos(
                                    provider.transcriptionCalls.get(2)
                                            - provider.transcriptionCalls.get(1))
                            .toMillis();
            assertThat(firstDelay).isGreaterThanOrEqualTo(1000);
            assertThat(secondDelay).isGreaterThanOrEqualTo(2000);
            System.out.printf(
                    "ASR experiment: 503, 429, success, observed call gaps %d ms and %d ms.%n",
                    firstDelay, secondDelay);
            var subtitles = browser.get(VIDEO + "/subtitles");
            assertThat(subtitles.path("status").asString()).isEqualTo("READY");
            var original = subtitles.path("segments").get(0);
            assertThat(original.path("startMs").asLong()).isEqualTo(1250);
            assertThat(original.path("endMs").asLong()).isEqualTo(3750);
            assertThat(browser.get("/api/videos/102/subtitles").path("status").asString())
                    .isEqualTo("UNAVAILABLE");
            var summary = browser.get(VIDEO + "/ai");
            assertThat(summary.path("status").asString()).isEqualTo("READY");
            assertThat(summary.path("questionsReady").asBoolean()).isTrue();
            assertThat(summary.path("chapters").get(0).path("startMs").asLong()).isEqualTo(1250);
            var catalog = browser.get("/api/videos?page&captions=true").path("items");
            assertThat(catalog.size()).isEqualTo(1);
            assertThat(catalog.get(0).path("id").asLong()).isEqualTo(101);
            assertThat(catalog.get(0).path("aiReady").asBoolean()).isTrue();
            assertThat(catalog.get(0).path("questionsReady").asBoolean()).isTrue();

            String version =
                    jdbc.queryForObject(
                            "SELECT index_version FROM video_subtitle_tracks WHERE video_id = 101",
                            String.class);
            var index = api.getBean(QdrantSubtitleIndex.class);
            index.upsert(
                    102,
                    version,
                    List.of(new SubtitleBlocks.Block("Java 线程池", List.of(9001L))),
                    List.of(new float[] {1, 0, 0}));
            index.upsert(
                    101,
                    "stale-version",
                    List.of(new SubtitleBlocks.Block("Java 线程池", List.of(9002L))),
                    List.of(new float[] {1, 0, 0}));
            assertThat(index.search(101, version, "Java 线程池", new float[] {1, 0, 0}))
                    .contains(original.path("id").asLong())
                    .doesNotContain(9001L, 9002L);
            verifyLexicalRetrieval(index);
            jdbc.update(
                    """
                    INSERT INTO video_subtitle_index_attempts
                        (version, video_id, track_id, task_id, execution_id, created_at)
                    SELECT 'stale-version', video_id, track_id, task_id, execution_id + 100,
                        CURRENT_TIMESTAMP(6) - INTERVAL 2 HOUR FROM video_subtitle_index_attempts WHERE version = ?
                    """,
                    version);
            jdbc.update(
                    """
                    UPDATE video_subtitle_index_attempts SET created_at = CURRENT_TIMESTAMP(6) - INTERVAL 2 HOUR
                    WHERE version = ?
                    """,
                    version);
            new SubtitleIndexCleanup(
                            api.getBean(AiRepository.class),
                            api.getBean(ProcessingTasks.class),
                            index)
                    .clean();
            assertThat(index.search(101, "stale-version", "Java 线程池", new float[] {1, 0, 0}))
                    .isEmpty();
            assertThat(index.search(101, version, "Java 线程池", new float[] {1, 0, 0}))
                    .contains(original.path("id").asLong());

            var answer = browser.question("怎样复用已有的工作线程？");
            assertThat(answer.statusCode()).isEqualTo(200);
            var answerBody = JSON.readTree(answer.body());
            assertThat(answerBody.path("insufficientEvidence").asBoolean()).isFalse();
            assertThat(answerBody.path("evidence").get(0)).isEqualTo(original);
            assertThat(
                            JSON.readTree(browser.question("伪造引用").body())
                                    .path("insufficientEvidence")
                                    .asBoolean())
                    .isTrue();
            assertThat(
                            JSON.readTree(browser.question("视频证据以外的问题").body())
                                    .path("insufficientEvidence")
                                    .asBoolean())
                    .isTrue();
            provider.duringChat.set(
                    () ->
                            jdbc.update(
                                    """
                    UPDATE video_subtitle_tracks SET index_version = 'replacement-version' WHERE video_id = 101
                    """));
            assertThat(
                            JSON.readTree(browser.question("字幕版本变更").body())
                                    .path("insufficientEvidence")
                                    .asBoolean())
                    .isTrue();
            jdbc.update(
                    "UPDATE video_subtitle_tracks SET index_version = ? WHERE video_id = 101",
                    version);
            provider.duringChat.set(
                    () -> jdbc.update("UPDATE videos SET status = 'DRAFT' WHERE id = 101"));
            assertThat(browser.question("线程池的关键词是什么？").statusCode()).isEqualTo(404);
            jdbc.update("UPDATE videos SET status = 'PUBLISHED' WHERE id = 101");
            assertThat(browser.question("线程池？").statusCode()).isEqualTo(429);
        }
    }

    private static void verifyLexicalRetrieval(QdrantSubtitleIndex index) {
        var blocks = new ArrayList<SubtitleBlocks.Block>();
        var vectors = new ArrayList<float[]>();
        for (long id = 2000; id < 2030; id++) {
            blocks.add(new SubtitleBlocks.Block("室内游泳馆的课程安排", List.of(id)));
            vectors.add(new float[] {1, 0, 0});
        }
        blocks.add(new SubtitleBlocks.Block("线程池负责复用工作线程", List.of(3000L)));
        vectors.add(new float[] {0, 1, 0});
        index.upsert(101, "lexical-test", blocks, vectors);
        assertThat(index.search(101, "lexical-test", "线程池", new float[] {1, 0, 0})).contains(3000L);
        assertThat(index.search(101, "lexical-test", "无匹配关键词", new float[] {1, 0, 0}))
                .doesNotContain(3000L);
    }

    private static String[] arguments(String profile, ProviderStub provider) {
        return new String[] {
            "--spring.profiles.active=" + profile,
            "--server.port=0",
            "--spring.main.keep-alive=false",
            "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
            "--spring.datasource.username=" + MYSQL.getUsername(),
            "--spring.datasource.password=" + MYSQL.getPassword(),
            "--spring.rabbitmq.host=" + RABBIT.getHost(),
            "--spring.rabbitmq.port=" + RABBIT.getAmqpPort(),
            "--spring.rabbitmq.username=" + RABBIT.getAdminUsername(),
            "--spring.rabbitmq.password=" + RABBIT.getAdminPassword(),
            "--spring.ai.model.chat=openai",
            "--spring.ai.model.embedding=openai",
            "--spring.ai.openai.api-key=stub-key",
            "--spring.ai.openai.base-url=" + provider.baseUrl(),
            "--kiravideo.ai.transcription-base-url=" + provider.baseUrl(),
            "--kiravideo.ai.transcription-api-key=stub-key",
            "--kiravideo.ai.hourly-question-limit=5",
            "--kiravideo.ai.qdrant-url=http://"
                    + QDRANT.getHost()
                    + ":"
                    + QDRANT.getMappedPort(6333),
            "--kiravideo.upload.recovery-enabled=false",
            "--kiravideo.ai.cleanup-enabled=false",
            "--kiravideo.media.cleanup-enabled=false"
        };
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class WorkerFixtures {

        @Bean
        @Primary
        ObjectStorage fixtureObjects() {
            var objects = mock(ObjectStorage.class);
            when(objects.open(anyString()))
                    .thenAnswer(
                            invocation ->
                                    new ByteArrayInputStream(
                                            new byte[] {
                                                (byte)
                                                        ("speech".equals(invocation.getArgument(0))
                                                                ? 1
                                                                : 0)
                                            }));
            return objects;
        }

        @Bean
        @Primary
        MediaTools fixtureMedia() throws Exception {
            var media = mock(MediaTools.class);
            when(media.extractAudio(any(Path.class), any(Path.class)))
                    .thenAnswer(
                            invocation -> {
                                Path source = invocation.getArgument(0);
                                if (Files.readAllBytes(source)[0] == 0) {
                                    return false;
                                }
                                Files.write(invocation.getArgument(1), new byte[] {1, 2, 3});
                                return true;
                            });
            return media;
        }
    }

    private static final class ProviderStub implements AutoCloseable {

        private final HttpServer server;
        private final AtomicBoolean multipartVerified = new AtomicBoolean();
        private final AtomicReference<Runnable> duringChat = new AtomicReference<>();
        private final List<Long> transcriptionCalls = new CopyOnWriteArrayList<>();

        private ProviderStub() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/v1/audio/transcriptions",
                    exchange -> {
                        byte[] requestBody = exchange.getRequestBody().readAllBytes();
                        String multipart = new String(requestBody, StandardCharsets.UTF_8);
                        multipartVerified.set(
                                "POST".equals(exchange.getRequestMethod())
                                        && "Bearer stub-key"
                                                .equals(
                                                        exchange.getRequestHeaders()
                                                                .getFirst("Authorization"))
                                        && Integer.toString(requestBody.length)
                                                .equals(
                                                        exchange.getRequestHeaders()
                                                                .getFirst("Content-Length"))
                                        && multipart.contains("audio/mpeg")
                                        && multipart.contains("audio.mp3")
                                        && multipart.contains("response_format")
                                        && multipart.contains("verbose_json"));
                        transcriptionCalls.add(System.nanoTime());
                        if (transcriptionCalls.size() <= 2) {
                            try (exchange) {
                                exchange.sendResponseHeaders(
                                        transcriptionCalls.size() == 1 ? 503 : 429, -1);
                            }
                            return;
                        }
                        respond(
                                exchange,
                                """
                        {"text":"Java 线程池会复用工作线程。","segments":[
                          {"start":1.25,"end":3.75,"text":"Java 线程池会复用工作线程。"},
                          {"start":4,"end":6,"text":"任务会进入阻塞队列。"}
                        ]}
                        """);
                    });
            server.createContext(
                    "/v1/embeddings",
                    exchange -> {
                        JsonNode input = JSON.readTree(exchange.getRequestBody()).path("input");
                        var data = new ArrayList<Map<String, Object>>();
                        for (int i = 0; i < (input.isArray() ? input.size() : 1); i++) {
                            data.add(
                                    Map.of(
                                            "object",
                                            "embedding",
                                            "index",
                                            i,
                                            "embedding",
                                            List.of(1, 0, 0)));
                        }
                        respond(
                                exchange,
                                JSON.writeValueAsString(
                                        Map.of(
                                                "object",
                                                "list",
                                                "model",
                                                "stub-embedding",
                                                "data",
                                                data,
                                                "usage",
                                                Map.of("prompt_tokens", 1, "total_tokens", 1))));
                    });
            server.createContext(
                    "/v1/chat/completions",
                    exchange -> {
                        JsonNode data =
                                JSON.readTree(
                                        JSON.readTree(exchange.getRequestBody())
                                                .path("messages")
                                                .get(1)
                                                .path("content")
                                                .asString());
                        long id = data.path("subtitles").get(0).path("id").asLong();
                        String question = data.path("question").asString("");
                        Object content =
                                switch (question) {
                                    case "" ->
                                            Map.of(
                                                    "summary",
                                                    "Java 线程池复用工作线程。",
                                                    "chapters",
                                                    List.of(
                                                            Map.of(
                                                                    "title",
                                                                    "线程池",
                                                                    "segmentId",
                                                                    id)));
                                    case "伪造引用" ->
                                            Map.of("answer", "伪造", "segmentIds", List.of(id, 9001));
                                    case "视频证据以外的问题" ->
                                            Map.of("answer", "", "segmentIds", List.of());
                                    default ->
                                            Map.of(
                                                    "answer",
                                                    "线程池复用工作线程。",
                                                    "segmentIds",
                                                    List.of(id));
                                };
                        Runnable action = duringChat.getAndSet(null);
                        if (action != null) {
                            action.run();
                        }
                        respond(
                                exchange,
                                JSON.writeValueAsString(
                                        Map.of(
                                                "id",
                                                "stub-chat",
                                                "object",
                                                "chat.completion",
                                                "model",
                                                "stub-chat",
                                                "created",
                                                1,
                                                "choices",
                                                List.of(
                                                        Map.of(
                                                                "index",
                                                                0,
                                                                "finish_reason",
                                                                "stop",
                                                                "message",
                                                                Map.of(
                                                                        "role",
                                                                        "assistant",
                                                                        "content",
                                                                        JSON.writeValueAsString(
                                                                                content)))))));
                    });
            server.start();
        }

        private String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        }

        private static void respond(HttpExchange exchange, String body) throws IOException {
            try (exchange) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
