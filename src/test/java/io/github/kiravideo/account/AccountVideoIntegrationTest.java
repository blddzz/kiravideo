package io.github.kiravideo.account;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.ibatis.annotations.Mapper;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import tools.jackson.databind.json.JsonMapper;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import javax.imageio.ImageIO;

@Testcontainers(disabledWithoutDocker = true)
class AccountVideoIntegrationTest {

    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");
    private static final String PASSWORD = "test-password-2026";

    @Test
    void accountsCanManageOnlyTheirOwnVideosAndVisitorsOnlySeePublishedOnes() throws Exception {
        try (var context =
                SpringApplication.run(
                        TestApplication.class,
                        "--server.port=0",
                        "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                        "--spring.datasource.username=" + MYSQL.getUsername(),
                        "--spring.datasource.password=" + MYSQL.getPassword())) {
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();
            try (var owner = new Browser(port);
                    var visitor = new Browser(port);
                    var other = new Browser(port)) {
                var credentials = credentials("ExampleOwner", PASSWORD);
                assertThat(owner.request("GET", "/api/auth/me", null, false).body())
                        .isEqualTo("null");
                assertThat(
                                owner.request("POST", "/api/auth/register", credentials, false)
                                        .statusCode())
                        .isEqualTo(403);
                var registered = owner.request("POST", "/api/auth/register", credentials, true);
                assertThat(registered.statusCode()).isEqualTo(201);
                assertThat(registered.body()).contains("exampleowner").doesNotContain(PASSWORD);
                assertThat(
                                owner.request(
                                                "POST",
                                                "/api/auth/register",
                                                credentials("EXAMPLEOWNER", PASSWORD),
                                                true)
                                        .statusCode())
                        .isEqualTo(409);

                var jdbc = context.getBean(JdbcTemplate.class);
                jdbc.update("DELETE FROM video_bloom_control");
                String hash =
                        jdbc.queryForObject(
                                "SELECT password_hash FROM users WHERE username = ?",
                                String.class,
                                "exampleowner");
                assertThat(hash).isNotEqualTo(PASSWORD);
                assertThat(
                                context.getBean(
                                                org.springframework.security.crypto.password
                                                        .PasswordEncoder.class)
                                        .matches(PASSWORD, hash))
                        .isTrue();

                assertThat(
                                owner.request(
                                                "POST",
                                                "/api/auth/login",
                                                credentials("exampleowner", "bad-password"),
                                                true)
                                        .statusCode())
                        .isEqualTo(401);
                String oldToken = owner.csrf();
                var loggedIn = owner.request("POST", "/api/auth/login", credentials, true);
                assertThat(loggedIn.statusCode()).isEqualTo(200);
                assertThat(loggedIn.headers().allValues("set-cookie"))
                        .anySatisfy(
                                cookie ->
                                        assertThat(cookie)
                                                .startsWith("JSESSIONID=")
                                                .contains("HttpOnly"));
                assertThat(owner.request("GET", "/api/auth/me", null, false).body())
                        .contains("exampleowner");
                assertThat(owner.csrf()).isNotEqualTo(oldToken);

                var create =
                        owner.request(
                                "POST",
                                "/api/videos",
                                """
                        {"title":"  Draft title  ","description":"Description"}
                        """,
                                true);
                assertThat(create.statusCode()).isEqualTo(201);
                var video = JsonMapper.builder().build().readTree(create.body());
                assertThat(video.get("title").asString()).isEqualTo("Draft title");
                assertThat(video.get("status").asString()).isEqualTo("DRAFT");
                assertThat(video.get("hlsReady").asBoolean()).isFalse();
                long id = video.get("id").asLong();
                String path = "/api/videos/" + id;

                other.registerAndLogin("OtherAuthor");
                assertThat(other.request("GET", path, null, false).statusCode()).isEqualTo(404);
                assertThat(
                                other.request("PATCH", path, "{\"title\":\"Unauthorized\"}", true)
                                        .statusCode())
                        .isEqualTo(404);
                assertThat(visitor.request("GET", "/api/videos", null, false).body())
                        .isEqualTo("[]");
                assertThat(visitor.request("GET", path, null, false).statusCode()).isEqualTo(404);
                assertThat(owner.request("GET", path, null, false).statusCode()).isEqualTo(200);
                assertThat(owner.request("GET", path + "/cover", null, false).statusCode())
                        .isEqualTo(404);
                assertThat(owner.createWithCover(new byte[] {1, 2, 3}).statusCode()).isEqualTo(400);
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM videos", Integer.class))
                        .isEqualTo(1);
                var png = new ByteArrayOutputStream();
                ImageIO.write(new BufferedImage(160, 90, BufferedImage.TYPE_INT_RGB), "png", png);
                var custom = owner.createWithCover(png.toByteArray());
                assertThat(custom.statusCode()).isEqualTo(201);
                long customId =
                        JsonMapper.builder().build().readTree(custom.body()).get("id").asLong();
                String customPath = "/api/videos/" + customId;
                assertThat(visitor.request("GET", customPath + "/cover", null, false).statusCode())
                        .isEqualTo(404);
                assertThat(other.request("GET", customPath + "/cover", null, false).statusCode())
                        .isEqualTo(404);
                var cover = owner.request("GET", customPath + "/cover", null, false);
                assertThat(cover.statusCode()).isEqualTo(200);
                assertThat(cover.headers().firstValue("content-type")).contains("image/jpeg");
                assertThat(cover.headers().firstValue("cache-control")).contains("no-store");
                jdbc.update(
                        "UPDATE videos SET hls_prefix = ? WHERE id = ?", "hls/custom/", customId);
                assertThat(owner.request("POST", customPath + "/publish", null, true).statusCode())
                        .isEqualTo(200);
                assertThat(visitor.request("GET", customPath + "/cover", null, false).statusCode())
                        .isEqualTo(200);
                assertThat(
                                owner.request("POST", customPath + "/unpublish", null, true)
                                        .statusCode())
                        .isEqualTo(200);
                assertThat(visitor.request("GET", customPath + "/cover", null, false).statusCode())
                        .isEqualTo(404);
                assertThat(owner.request("DELETE", customPath, null, true).statusCode())
                        .isEqualTo(204);
                assertThat(
                                jdbc.queryForObject(
                                        "SELECT COUNT(*) FROM video_custom_covers", Integer.class))
                        .isZero();
                assertThat(owner.request("GET", "/api/me/videos", null, false).body())
                        .contains("Draft title");
                assertThat(
                                owner.request("PATCH", path, "{\"title\":\"Edited title\"}", true)
                                        .body())
                        .contains("Edited title", "Description");
                assertThat(owner.request("POST", path + "/publish", null, true).statusCode())
                        .isEqualTo(409);

                jdbc.update("UPDATE videos SET hls_prefix = ? WHERE id = ?", "hls/test", id);
                assertThat(owner.request("POST", path + "/publish", null, true).statusCode())
                        .isEqualTo(200);
                assertThat(visitor.request("GET", "/api/videos", null, false).body())
                        .contains("Edited title");
                assertThat(visitor.request("GET", path, null, false).statusCode()).isEqualTo(200);
                assertThat(owner.request("POST", path + "/unpublish", null, true).statusCode())
                        .isEqualTo(200);
                assertThat(
                                jdbc.queryForObject(
                                        "SELECT COUNT(*) FROM catalog_cache_refresh_outbox",
                                        Integer.class))
                        .isZero();
                assertThat(visitor.request("GET", path, null, false).statusCode()).isEqualTo(404);

                assertThat(owner.request("DELETE", path, null, true).statusCode()).isEqualTo(204);
                assertThat(owner.request("GET", path, null, false).statusCode()).isEqualTo(404);
                assertThat(owner.request("GET", "/api/me/videos", null, false).body())
                        .isEqualTo("[]");
                assertThat(owner.request("POST", "/api/auth/logout", null, true).statusCode())
                        .isEqualTo(204);
                assertThat(owner.request("GET", "/api/me/videos", null, false).statusCode())
                        .isEqualTo(401);

                long authorId =
                        jdbc.queryForObject(
                                "SELECT id FROM users WHERE username = 'exampleowner'", Long.class);
                for (int i = 0; i < 25; i++) {
                    jdbc.update(
                            "INSERT INTO videos (author_id, title, description, status) VALUES (?, ?, '', 'PUBLISHED')",
                            authorId,
                            "Video " + i);
                }
                jdbc.update(
                        """
                        INSERT INTO videos (author_id, title, description, status, subtitle_state)
                        VALUES (?, '100%_ready', '', 'PUBLISHED', 'READY'),
                               (?, '100%_hidden', '', 'DRAFT', 'READY'),
                               (?, '100xxready', '', 'PUBLISHED', 'READY')
                        """,
                        authorId, authorId, authorId);
                var json = JsonMapper.builder().build();
                var first =
                        json.readTree(
                                visitor.request("GET", "/api/videos?page", null, false).body());
                assertThat(first.path("items").size()).isEqualTo(24);
                long cursor = first.path("nextCursor").asLong();
                assertThat(cursor).isEqualTo(first.path("items").get(23).path("id").asLong());
                var second =
                        json.readTree(
                                visitor.request(
                                                "GET",
                                                "/api/videos?page&before=" + cursor,
                                                null,
                                                false)
                                        .body());
                assertThat(second.path("items").size()).isEqualTo(3);
                for (var item : second.path("items")) {
                    assertThat(item.path("id").asLong()).isLessThan(cursor);
                }
                assertThat(second.path("nextCursor").isNull()).isTrue();
                var filtered =
                        json.readTree(
                                visitor.request(
                                                "GET",
                                                "/api/videos?page&captions=true&q=100%25_",
                                                null,
                                                false)
                                        .body());
                assertThat(filtered.path("items").size()).isEqualTo(1);
                assertThat(filtered.path("items").get(0).path("title").asString())
                        .isEqualTo("100%_ready");
                assertThat(
                                visitor.request("GET", "/api/videos?page&before=0", null, false)
                                        .statusCode())
                        .isEqualTo(400);
            }
        }
    }

    private static String credentials(String username, String password) {
        return """
                {"username":"%s","password":"%s"}
                """
                .formatted(username, password);
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @ComponentScan({
        "io.github.kiravideo.account",
        "io.github.kiravideo.video",
        "io.github.kiravideo.infra.storage",
        "io.github.kiravideo.infra.web",
        "io.github.kiravideo.infra.database"
    })
    @MapperScan(
            basePackages = {"io.github.kiravideo.account", "io.github.kiravideo.video"},
            annotationClass = Mapper.class)
    static class TestApplication {}

    private static final class Browser implements AutoCloseable {

        private final int port;
        private final CookieManager cookies =
                new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER);
        private final HttpClient client =
                HttpClient.newBuilder()
                        .cookieHandler(cookies)
                        .connectTimeout(Duration.ofSeconds(5))
                        .build();

        private Browser(int port) {
            this.port = port;
        }

        private void registerAndLogin(String username) throws IOException, InterruptedException {
            request("GET", "/api/auth/me", null, false);
            assertThat(
                            request(
                                            "POST",
                                            "/api/auth/register",
                                            credentials(username, PASSWORD),
                                            true)
                                    .statusCode())
                    .isEqualTo(201);
            assertThat(
                            request(
                                            "POST",
                                            "/api/auth/login",
                                            credentials(username, PASSWORD),
                                            true)
                                    .statusCode())
                    .isEqualTo(200);
            request("GET", "/api/auth/me", null, false);
        }

        private HttpResponse<String> request(
                String method, String path, String body, boolean withCsrf)
                throws IOException, InterruptedException {
            var request =
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                            .timeout(Duration.ofSeconds(5))
                            .method(
                                    method,
                                    body == null
                                            ? HttpRequest.BodyPublishers.noBody()
                                            : HttpRequest.BodyPublishers.ofString(body));
            if (body != null) {
                request.header("Content-Type", "application/json");
            }
            if (withCsrf) {
                request.header("X-XSRF-TOKEN", csrf());
            }
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        private HttpResponse<String> createWithCover(byte[] image)
                throws IOException, InterruptedException {
            String boundary = "kiravideo-cover-test";
            var header =
                    """
                    --%1$s
                    Content-Disposition: form-data; name="video"
                    Content-Type: application/json

                    {"title":"Custom cover","description":""}
                    --%1$s
                    Content-Disposition: form-data; name="cover"; filename="cover.png"
                    Content-Type: image/png

                    """
                            .formatted(boundary)
                            .replace("\n", "\r\n");
            var request =
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/videos"))
                            .timeout(Duration.ofSeconds(5))
                            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                            .header("X-XSRF-TOKEN", csrf())
                            .POST(
                                    HttpRequest.BodyPublishers.concat(
                                            HttpRequest.BodyPublishers.ofString(header),
                                            HttpRequest.BodyPublishers.ofByteArray(image),
                                            HttpRequest.BodyPublishers.ofString(
                                                    "\r\n--" + boundary + "--\r\n")))
                            .build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        private String csrf() {
            return cookies.getCookieStore().getCookies().stream()
                    .filter(cookie -> "XSRF-TOKEN".equals(cookie.getName()))
                    .map(HttpCookie::getValue)
                    .findFirst()
                    .orElseThrow();
        }

        @Override
        public void close() {
            client.close();
        }
    }
}
