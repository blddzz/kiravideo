package io.github.kiravideo.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.github.kiravideo.KiraVideoApplication;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

@Testcontainers(disabledWithoutDocker = true)
class RedisSessionIntegrationTest {

    private static final String REDIS_PASSWORD = "redis-session-test-password";
    private static final String SESSION_COOKIE = "KIRAVIDEO_TEST_SESSION";
    private static final String CREDENTIALS =
            """
            {"username":"redis_owner","password":"session-test-password"}
            """;

    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(
                            "redis:7.4.10-alpine@sha256:e7723ff73d963f5cc6d9c4643ea3d989527a402a319239054e9472a7fb9219a2")
                    .withExposedPorts(6379)
                    .withCommand("redis-server", "--requirepass", REDIS_PASSWORD);

    @Test
    void sharesLoginAndRevokesPrivateVideoStreamAfterLogoutOnAnotherApi() throws Exception {
        try (var first = startApi();
                var second = startApi();
                var browser = new Browser()) {
            int firstPort = port(first);
            int secondPort = port(second);
            assertThat(browser.send(firstPort, "GET", "/api/auth/me", null).body())
                    .isEqualTo("null");
            assertThat(
                            browser.send(firstPort, "POST", "/api/auth/register", CREDENTIALS)
                                    .statusCode())
                    .isEqualTo(201);
            var login = browser.send(firstPort, "POST", "/api/auth/login", CREDENTIALS);
            assertThat(login.statusCode()).isEqualTo(200);
            assertThat(login.headers().allValues("set-cookie"))
                    .anySatisfy(
                            cookie ->
                                    assertThat(cookie)
                                            .startsWith(SESSION_COOKIE + "=")
                                            .contains("HttpOnly", "SameSite=Lax"));
            assertThat(browser.send(secondPort, "GET", "/api/auth/me", null).body())
                    .contains("redis_owner");
            var draft =
                    browser.send(
                            secondPort, "POST", "/api/videos", "{\"title\":\"Private draft\"}");
            assertThat(draft.statusCode()).isEqualTo(201);
            long video = JsonMapper.builder().build().readTree(draft.body()).path("id").asLong();

            var redis = first.getBean(StringRedisTemplate.class);
            var keys = redis.keys("kiravideo:session:sessions:*");
            assertThat(keys).hasSize(1);
            String key = keys.iterator().next();
            assertThat(redis.getExpire(key)).isBetween(1700L, 1800L);

            var stream =
                    browser.client.send(
                            HttpRequest.newBuilder(
                                            browser.uri(
                                                    firstPort, "/api/videos/" + video + "/events"))
                                    .timeout(Duration.ofSeconds(5))
                                    .header("Accept", "text/event-stream")
                                    .build(),
                            HttpResponse.BodyHandlers.ofInputStream());
            assertThat(stream.statusCode()).isEqualTo(200);
            try (var reader =
                    new BufferedReader(
                            new InputStreamReader(stream.body(), StandardCharsets.UTF_8))) {
                assertTimeoutPreemptively(
                        Duration.ofSeconds(5),
                        () -> {
                            assertThat(reader.readLine()).isEqualTo("event:status");
                            assertThat(reader.readLine()).contains("\"tasks\":[]");
                        });
                String oldSession = browser.cookie(SESSION_COOKIE);
                assertThat(browser.send(secondPort, "POST", "/api/auth/logout", null).statusCode())
                        .isEqualTo(204);
                assertThat(redis.hasKey(key)).isFalse();
                // Drive the same scheduled reconciliation after logout so a pre-logout heartbeat
                // cannot be buffered and mistaken for a post-logout data leak.
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                        first.getBean("videoEventBroadcaster"), "reconcile");
                assertTimeoutPreemptively(
                        Duration.ofSeconds(5),
                        () ->
                                assertThat(
                                                reader.lines()
                                                        .filter(line -> line.startsWith("data:"))
                                                        .toList())
                                        .isEmpty());
                var reused =
                        HttpRequest.newBuilder(browser.uri(firstPort, "/api/me/videos"))
                                .timeout(Duration.ofSeconds(5))
                                .header("Cookie", SESSION_COOKIE + "=" + oldSession)
                                .build();
                try (var replay = HttpClient.newHttpClient()) {
                    assertThat(
                                    replay.send(reused, HttpResponse.BodyHandlers.discarding())
                                            .statusCode())
                            .isEqualTo(401);
                }
            }

            browser.send(firstPort, "GET", "/api/auth/me", null);
            assertThat(browser.send(firstPort, "POST", "/api/auth/login", CREDENTIALS).statusCode())
                    .isEqualTo(200);
            keys = redis.keys("kiravideo:session:sessions:*");
            assertThat(keys).hasSize(1);
            String expiring = keys.iterator().next();
            redis.expire(expiring, Duration.ofMillis(150));
            await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(redis.hasKey(expiring)).isFalse());
            assertThat(browser.send(secondPort, "GET", "/api/me/videos", null).statusCode())
                    .isEqualTo(401);
        }
    }

    private ConfigurableApplicationContext startApi() {
        return SpringApplication.run(
                KiraVideoApplication.class,
                "--server.port=0",
                "--spring.profiles.active=api,redis-session",
                "--server.servlet.session.cookie.name=" + SESSION_COOKIE,
                "--kiravideo.tasks.messaging-enabled=false",
                "--kiravideo.upload.recovery-enabled=false",
                "--kiravideo.media.status-check-interval=PT1H",
                "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                "--spring.datasource.username=" + MYSQL.getUsername(),
                "--spring.datasource.password=" + MYSQL.getPassword(),
                "--spring.data.redis.host=" + REDIS.getHost(),
                "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                "--spring.data.redis.password=" + REDIS_PASSWORD);
    }

    private int port(ConfigurableApplicationContext app) {
        return ((WebServerApplicationContext) app).getWebServer().getPort();
    }

    private static final class Browser implements AutoCloseable {
        private final CookieManager cookies =
                new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER);
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        private URI uri(int port, String path) {
            return URI.create("http://127.0.0.1:" + port + path);
        }

        private String cookie(String name) {
            return cookies.getCookieStore().getCookies().stream()
                    .filter(cookie -> name.equals(cookie.getName()))
                    .map(HttpCookie::getValue)
                    .findFirst()
                    .orElseThrow();
        }

        private HttpResponse<String> send(int port, String method, String path, String body)
                throws Exception {
            var request =
                    HttpRequest.newBuilder(uri(port, path))
                            .timeout(Duration.ofSeconds(5))
                            .method(
                                    method,
                                    body == null
                                            ? HttpRequest.BodyPublishers.noBody()
                                            : HttpRequest.BodyPublishers.ofString(body));
            if (body != null) {
                request.header("Content-Type", "application/json");
            }
            if ("POST".equals(method)) {
                request.header("X-XSRF-TOKEN", cookie("XSRF-TOKEN"));
            }
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        @Override
        public void close() {
            client.close();
        }
    }
}
