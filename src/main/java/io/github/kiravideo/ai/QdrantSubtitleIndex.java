package io.github.kiravideo.ai;

import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
class QdrantSubtitleIndex {

    private static final int RESULTS = 12;
    private static final int PREFETCH = 24;
    private static final Map<String, Object> TEXT_INDEX =
            Map.of("type", "text", "tokenizer", "multilingual", "scoring", true);

    private final RestClient client;
    private final String collection;

    QdrantSubtitleIndex(AiSettings settings) {
        var builder =
                AiConfiguration.restClient(
                        settings.qdrantUrl(), settings.connectTimeout(), settings.qdrantTimeout());
        if (settings.qdrantApiKey() != null && !settings.qdrantApiKey().isBlank()) {
            builder.defaultHeader("api-key", settings.qdrantApiKey());
        }
        this.client = builder.build();
        this.collection = "/collections/" + settings.qdrantCollection();
    }

    void prepare(int dimension) {
        JsonNode metadata;
        try {
            metadata = metadata();
        } catch (HttpClientErrorException.NotFound ex) {
            try {
                put(
                        collection,
                        Map.of(
                                "vectors",
                                Map.of("dense", Map.of("size", dimension, "distance", "Cosine"))));
            } catch (HttpClientErrorException.Conflict concurrentCreate) {
                // Another indexer prepared the same collection.
            }
            metadata = metadata();
        }
        int configuredSize =
                metadata.path("config")
                        .path("params")
                        .path("vectors")
                        .path("dense")
                        .path("size")
                        .asInt();
        if (configuredSize != dimension) {
            throw new IllegalStateException(
                    "Qdrant dense vector dimension differs from the embedding model");
        }
        JsonNode indexes = metadata.path("payload_schema");
        ensurePayloadIndex(indexes, "videoId", "integer");
        ensurePayloadIndex(indexes, "indexVersion", "keyword");
        ensurePayloadIndex(indexes, "text", TEXT_INDEX);
    }

    void upsert(
            long videoId,
            String version,
            List<SubtitleBlocks.Block> blocks,
            List<float[]> vectors) {
        if (vectors.size() != blocks.size()) {
            throw new IllegalStateException("Embedding response count does not match input count");
        }
        var points = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < blocks.size(); i++) {
            SubtitleBlocks.Block block = blocks.get(i);
            String identity = version + ":" + block.segmentIds().getFirst();
            points.add(
                    Map.of(
                            "id", UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)),
                            "vector", Map.of("dense", vectors.get(i)),
                            "payload",
                                    Map.of(
                                            "videoId",
                                            videoId,
                                            "indexVersion",
                                            version,
                                            "text",
                                            block.text(),
                                            "segmentIds",
                                            block.segmentIds())));
        }
        put(collection + "/points?wait=true", Map.of("points", points));
    }

    List<Long> search(long videoId, String indexVersion, String question, float[] vector) {
        var filter = filter(videoId, indexVersion);
        var dense = Map.of("query", vector, "using", "dense", "filter", filter, "limit", PREFETCH);
        var keyword =
                Map.of(
                        "query",
                        Map.of("text", question),
                        "using",
                        "text",
                        "filter",
                        filter,
                        "limit",
                        PREFETCH);
        var query =
                Map.of(
                        "prefetch",
                        List.of(dense, keyword),
                        "query",
                        Map.of("rrf", Map.of()),
                        "filter",
                        filter,
                        "limit",
                        RESULTS,
                        "with_payload",
                        List.of("videoId", "indexVersion", "segmentIds"));
        JsonNode result =
                client.post()
                        .uri(collection + "/points/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(query)
                        .retrieve()
                        .body(JsonNode.class);
        if (result == null || !result.path("result").path("points").isArray()) {
            throw new IllegalStateException("Qdrant query response has no points array");
        }
        var ids = new LinkedHashSet<Long>();
        for (JsonNode point : result.path("result").path("points")) {
            JsonNode payload = point.path("payload");
            if (payload.path("videoId").asLong(-1) == videoId
                    && indexVersion.equals(payload.path("indexVersion").asString())) {
                for (JsonNode id : payload.path("segmentIds")) {
                    if (id.isIntegralNumber() && id.canConvertToLong() && id.asLong() > 0) {
                        ids.add(id.asLong());
                    }
                }
            }
        }
        return List.copyOf(ids);
    }

    void delete(long videoId, String version) {
        try {
            client.post()
                    .uri(collection + "/points/delete?wait=true")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("filter", filter(videoId, version)))
                    .retrieve()
                    .toBodilessEntity();
        } catch (HttpClientErrorException.NotFound missingCollection) {
            // An attempt may have failed before the collection was created.
        }
    }

    private JsonNode metadata() {
        JsonNode result = client.get().uri(collection).retrieve().body(JsonNode.class);
        if (result == null || !result.path("result").isObject()) {
            throw new IllegalStateException("Qdrant collection response has no metadata");
        }
        return result.path("result");
    }

    private void ensurePayloadIndex(JsonNode indexes, String name, Object schema) {
        if (!indexes.has(name)) {
            put(
                    collection + "/index?wait=true",
                    Map.of("field_name", name, "field_schema", schema));
        }
    }

    private void put(String path, Object body) {
        client.put()
                .uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .toBodilessEntity();
    }

    private static Map<String, Object> filter(long videoId, String version) {
        return Map.of(
                "must",
                List.of(
                        Map.of("key", "videoId", "match", Map.of("value", videoId)),
                        Map.of("key", "indexVersion", "match", Map.of("value", version))));
    }
}
