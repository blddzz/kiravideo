package io.github.kiravideo.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

@EnabledIfEnvironmentVariable(named = "KIRAVIDEO_MINIO_TEST", matches = "true")
class MinioStorageTest {

    @Test
    void browserCanUploadPartsAndReadOnlySignedObjects() throws Exception {
        String port = environment("MINIO_PORT", "9000");
        var settings =
                new StorageConfiguration.Settings(
                        URI.create(environment("MINIO_ENDPOINT", "http://127.0.0.1:" + port)),
                        URI.create(
                                environment("MINIO_PUBLIC_ENDPOINT", "http://localhost:" + port)),
                        environment(
                                "MINIO_ACCESS_KEY", environment("MINIO_ROOT_USER", "kiravideo")),
                        environment(
                                "MINIO_SECRET_KEY",
                                environment("MINIO_ROOT_PASSWORD", "kiravideo-local")),
                        "kiravideo-test-" + UUID.randomUUID());
        var configuration = new StorageConfiguration();
        try (var client = configuration.storageClient(settings);
                var presigner = configuration.storagePresigner(settings);
                var browser =
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            var storage = configuration.objectStorage(client, presigner, settings);
            String key = "originals/video/source.mp4";
            byte[] first = new byte[5 * 1024 * 1024];
            first[0] = 42;
            byte[] last = {11, 22, 33};
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(first);
            String fingerprint = HexFormat.of().formatHex(digest.digest(last));
            String upload = storage.startUpload(key, "video/mp4", Map.of("sha256", fingerprint));
            try {
                URI firstUrl = storage.signPart(key, upload, 1, Duration.ofMinutes(1));
                assertThat(firstUrl.getAuthority())
                        .isEqualTo(settings.publicEndpoint().getAuthority());
                var preflight =
                        browser.send(
                                HttpRequest.newBuilder(firstUrl)
                                        .header("Origin", "http://127.0.0.1:5173")
                                        .header("Access-Control-Request-Method", "PUT")
                                        .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                                        .build(),
                                HttpResponse.BodyHandlers.discarding());
                assertThat(preflight.statusCode()).isBetween(200, 299);
                assertThat(preflight.headers().firstValue("Access-Control-Allow-Origin"))
                        .isPresent();
                put(browser, firstUrl, first);
                assertThat(storage.parts(key, upload))
                        .extracting(ObjectStorage.Part::partNumber)
                        .containsExactly(1);

                put(browser, storage.signPart(key, upload, 2, Duration.ofMinutes(1)), last);
                var parts = storage.parts(key, upload);
                assertThat(parts)
                        .extracting(ObjectStorage.Part::size)
                        .containsExactly((long) first.length, 3L);
                storage.completeUpload(key, upload, parts);
                assertThat(storage.stat(key))
                        .contains(
                                new ObjectStorage.ObjectInfo(
                                        first.length + 3L, Map.of("sha256", fingerprint)));

                URI unsigned =
                        settings.publicEndpoint().resolve("/" + settings.bucket() + "/" + key);
                var denied =
                        browser.send(
                                HttpRequest.newBuilder(unsigned).build(),
                                HttpResponse.BodyHandlers.discarding());
                assertThat(denied.statusCode()).isEqualTo(403);
                URI download = storage.signDownload(key, Duration.ofMinutes(1));
                var accepted =
                        browser.send(
                                HttpRequest.newBuilder(download).build(),
                                HttpResponse.BodyHandlers.ofByteArray());
                assertThat(accepted.statusCode()).isEqualTo(200);
                assertThat(HexFormat.of().formatHex(digest.digest(accepted.body())))
                        .isEqualTo(fingerprint);
            } finally {
                storage.abortUpload(key, upload);
                storage.delete(key);
                client.deleteBucket(request -> request.bucket(settings.bucket()));
            }
        }
    }

    private void put(HttpClient browser, URI url, byte[] body) throws Exception {
        var request =
                HttpRequest.newBuilder(url)
                        .timeout(Duration.ofSeconds(20))
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build();
        assertThat(browser.send(request, HttpResponse.BodyHandlers.discarding()).statusCode())
                .isEqualTo(200);
    }

    private String environment(String name, String defaultValue) {
        return System.getenv().getOrDefault(name, defaultValue);
    }
}
