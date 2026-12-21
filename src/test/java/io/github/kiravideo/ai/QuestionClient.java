package io.github.kiravideo.ai;

import static org.assertj.core.api.Assertions.assertThat;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

final class QuestionClient implements AutoCloseable {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final String video;

    private final CookieManager cookies = new CookieManager();
    private final HttpClient http =
            HttpClient.newBuilder()
                    .cookieHandler(cookies)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
    private final String base;

    QuestionClient(int port, String video) {
        this.video = video;
        base = "http://127.0.0.1:" + port;
    }

    long registerAndLogin(String username) throws Exception {
        get("/api/auth/me");
        assertThat(post("/api/auth/register", credentials(username)).statusCode()).isEqualTo(201);
        return login(username);
    }

    long login(String username) throws Exception {
        get("/api/auth/me");
        assertThat(post("/api/auth/login", credentials(username)).statusCode()).isEqualTo(200);
        return get("/api/auth/me").path("id").asLong();
    }

    private Map<String, String> credentials(String username) {
        return Map.of("username", username, "password", "test-password-2026");
    }

    JsonNode get(String path) throws Exception {
        var response = http.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    HttpResponse<String> question(String question) throws Exception {
        return post(video + "/questions", Map.of("question", question));
    }

    private HttpResponse<String> post(String path, Object value) throws Exception {
        String csrf =
                cookies.getCookieStore().getCookies().stream()
                        .filter(cookie -> cookie.getName().equals("XSRF-TOKEN"))
                        .map(HttpCookie::getValue)
                        .findFirst()
                        .orElseThrow();
        return http.send(
                request(path)
                        .header("Content-Type", "application/json")
                        .header("X-XSRF-TOKEN", csrf)
                        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(value)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(15));
    }

    @Override
    public void close() {
        http.close();
    }
}
