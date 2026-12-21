package io.github.kiravideo;

import static org.assertj.core.api.Assertions.assertThat;

import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sun.net.httpserver.HttpServer;

import org.apache.ibatis.annotations.Mapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

class StartupCompatibilityTest {

    @Test
    void apiServesHealthAndQueriesFlywayMigratedDatabase() throws Exception {
        try (var context = start("api", "--server.port=0")) {
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();
            var request =
                    HttpRequest.newBuilder(
                                    URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                            .timeout(Duration.ofSeconds(5))
                            .build();

            try (var client = HttpClient.newHttpClient()) {
                var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.body()).contains("\"status\":\"UP\"");
            }
            assertThat(context.getBean(ProbeMapper.class).selectCount(null)).isEqualTo(1L);
            assertThat(context.getBeansOfType(ChatModel.class)).isEmpty();
            assertThat(context.getBeansOfType(EmbeddingModel.class)).isEmpty();
        }
    }

    @Test
    void workerHasNoWebServerAndCanCallChatAndEmbeddingModels() throws IOException {
        var stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        respond(
                stub,
                "/v1/chat/completions",
                """
                {"id":"chat-test","object":"chat.completion","created":1,"model":"chat-test",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"ready"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                """);
        respond(
                stub,
                "/v1/embeddings",
                """
                {"object":"list","model":"embedding-test","data":[{"object":"embedding","index":0,"embedding":[0.25,0.5]}],
                 "usage":{"prompt_tokens":1,"total_tokens":1}}
                """);
        stub.start();
        try (var context =
                start(
                        "worker",
                        "--spring.ai.model.chat=openai",
                        "--spring.ai.model.embedding=openai",
                        "--spring.ai.openai.api-key=local-test",
                        "--spring.ai.openai.base-url=http://127.0.0.1:"
                                + stub.getAddress().getPort()
                                + "/v1")) {
            assertThat(context).isNotInstanceOf(WebServerApplicationContext.class);
            assertThat(context.getBean(ProbeMapper.class).selectCount(null)).isEqualTo(1L);
            assertThat(context.getBean(ChatModel.class).call("ping")).isEqualTo("ready");
            assertThat(context.getBean(EmbeddingModel.class).embed("ping"))
                    .containsExactly(0.25f, 0.5f);
        } finally {
            stub.stop(0);
        }
    }

    private ConfigurableApplicationContext start(String role, String... extraArgs) {
        var args =
                new ArrayList<>(
                        List.of(
                                "--spring.profiles.active=" + role,
                                "--spring.datasource.url=jdbc:h2:mem:" + role,
                                "--spring.datasource.username=sa",
                                "--spring.datasource.password=",
                                "--spring.flyway.locations=classpath:db/compatibility",
                                "--management.health.rabbit.enabled=false",
                                "--kiravideo.tasks.messaging-enabled=false",
                                "--kiravideo.upload.recovery-enabled=false"));
        args.addAll(List.of(extraArgs));
        return SpringApplication.run(KiraVideoApplication.class, args.toArray(String[]::new));
    }

    private void respond(HttpServer server, String path, String json) {
        server.createContext(
                path,
                exchange -> {
                    try (exchange) {
                        exchange.getRequestBody().readAllBytes();
                        byte[] body = json.getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                    }
                });
    }

    @TableName("compatibility_probe")
    record ProbeRow(Long id) {}

    @Mapper
    interface ProbeMapper extends BaseMapper<ProbeRow> {}
}
