package io.github.kiravideo.ai;

import io.github.kiravideo.task.PermanentTaskFailure;
import io.github.kiravideo.task.TransientProviderFailure;

import org.springframework.context.annotation.Profile;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@Component
@Profile("worker")
class SiliconFlowTranscription {

    private static final MediaType MP3 = MediaType.parseMediaType("audio/mpeg");

    private final RestClient client;
    private final AiSettings settings;

    SiliconFlowTranscription(AiSettings settings) {
        this.settings = settings;
        this.client =
                AiConfiguration.restClient(
                                settings.transcriptionBaseUrl(),
                                settings.connectTimeout(),
                                settings.transcriptionTimeout())
                        // SiliconFlow requires Content-Length for multipart audio uploads.
                        .bufferContent((uri, method) -> true)
                        .build();
    }

    void requireConfigured() throws PermanentTaskFailure {
        if (settings.transcriptionApiKey() == null || settings.transcriptionApiKey().isBlank()) {
            throw new PermanentTaskFailure("ASR_NOT_CONFIGURED");
        }
    }

    List<SubtitleRepository.RawSegment> transcribe(Path audio) throws PermanentTaskFailure {
        requireConfigured();
        var parts = new MultipartBodyBuilder();
        parts.part("file", new FileSystemResource(audio), MP3);
        parts.part("model", settings.transcriptionModel());
        parts.part("response_format", "verbose_json");
        try {
            JsonNode result =
                    client.post()
                            .uri("/audio/transcriptions")
                            .headers(
                                    headers ->
                                            headers.setBearerAuth(settings.transcriptionApiKey()))
                            .contentType(MediaType.MULTIPART_FORM_DATA)
                            .body(parts.build())
                            .retrieve()
                            .body(JsonNode.class);
            return timestampSegments(result);
        } catch (HttpClientErrorException ex) {
            if (ex.getStatusCode() == HttpStatus.UNAUTHORIZED
                    || ex.getStatusCode() == HttpStatus.FORBIDDEN) {
                throw new PermanentTaskFailure("ASR_ACCESS_DENIED");
            }
            if (ex.getStatusCode() != HttpStatus.TOO_MANY_REQUESTS
                    && ex.getStatusCode() != HttpStatus.REQUEST_TIMEOUT) {
                throw new PermanentTaskFailure("ASR_REQUEST_REJECTED");
            }
            throw new TransientProviderFailure("ASR_TEMPORARY", ex);
        } catch (HttpServerErrorException ex) {
            if (ex.getStatusCode() == HttpStatus.NOT_IMPLEMENTED
                    || ex.getStatusCode() == HttpStatus.HTTP_VERSION_NOT_SUPPORTED) {
                throw new PermanentTaskFailure("ASR_REQUEST_REJECTED");
            }
            throw new TransientProviderFailure("ASR_TEMPORARY", ex);
        } catch (ResourceAccessException ex) {
            throw new TransientProviderFailure("ASR_TEMPORARY", ex);
        }
    }

    static List<SubtitleRepository.RawSegment> timestampSegments(JsonNode response)
            throws PermanentTaskFailure {
        if (response == null || !response.isObject()) {
            throw new PermanentTaskFailure("ASR_TIMESTAMPS_UNAVAILABLE");
        }
        var nodes = response.path("segments");
        if (!nodes.isArray()) {
            if (response.path("text").isString() && response.path("text").asString().isBlank()) {
                return List.of();
            }
            throw new PermanentTaskFailure("ASR_TIMESTAMPS_UNAVAILABLE");
        }
        var segments = new ArrayList<SubtitleRepository.RawSegment>();
        for (JsonNode node : nodes) {
            if (!node.path("text").isString()) {
                throw new PermanentTaskFailure("ASR_INVALID_SEGMENT");
            }
            String text = node.path("text").asString().strip();
            if (text.isEmpty()) {
                continue;
            }
            long startMs = millis(node.path("start"));
            long endMs = millis(node.path("end"));
            if (endMs <= startMs || text.length() > 8_000) {
                throw new PermanentTaskFailure("ASR_INVALID_SEGMENT");
            }
            segments.add(new SubtitleRepository.RawSegment(text, startMs, endMs));
        }
        if (segments.isEmpty() && !response.path("text").asString("").isBlank()) {
            throw new PermanentTaskFailure("ASR_TIMESTAMPS_UNAVAILABLE");
        }
        segments.sort(Comparator.comparingLong(SubtitleRepository.RawSegment::startMs));
        return List.copyOf(segments);
    }

    private static long millis(JsonNode time) throws PermanentTaskFailure {
        if (!time.isNumber()
                || !Double.isFinite(time.asDouble())
                || time.asDouble() < 0
                || time.asDouble() >= Long.MAX_VALUE / 1000.0) {
            throw new PermanentTaskFailure("ASR_INVALID_SEGMENT");
        }
        return Math.round(time.asDouble() * 1000);
    }
}
