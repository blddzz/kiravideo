package io.github.kiravideo.infra.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;

import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;

class VideoBloomRedisTest {
    private static final String NAMESPACE = "91866c25-e181-4b8e-b770-e0eee1e8ca84";
    private static final String MARKER = "72d2ee72-3341-42fb-a2b1-bcf053206369";
    private final JsonMapper json = JsonMapper.builder().build();

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"{broken", "null", "{}"})
    void activeReturnsNullForMissingOrMalformedManifests(String raw) {
        assertThat(backendWithManifest(raw).active(NAMESPACE)).isNull();
    }

    @Test
    void activeReturnsOnlyValidatedManifestMetadata() {
        var manifest =
                new VideoBloomRedis.Manifest(
                        VideoBloomLayout.VERSION,
                        NAMESPACE,
                        VideoBloomRedis.scope(NAMESPACE) + ":g:" + MARKER,
                        MARKER,
                        100,
                        1024,
                        5,
                        123456);
        var generation = backendWithManifest(json.writeValueAsString(manifest)).active(NAMESPACE);

        assertThat(generation).isNotNull();
        assertThat(generation.namespace()).isEqualTo(NAMESPACE);
        assertThat(generation.upperId()).isEqualTo(100);
        assertThat(generation.builtAt()).isEqualTo(123456);
    }

    @SuppressWarnings("unchecked")
    private VideoBloomBackend backendWithManifest(String raw) {
        var redis = mock(RedissonClient.class);
        RBucket<String> bucket = mock(RBucket.class);
        when(redis.<String>getBucket(VideoBloomRedis.activeKey(NAMESPACE), StringCodec.INSTANCE))
                .thenReturn(bucket);
        when(bucket.get()).thenReturn(raw);
        return new VideoBloomRedis(
                redis,
                json,
                new VideoBloomSettings(
                        1000,
                        0.001,
                        1024 * 1024,
                        100,
                        Duration.ofSeconds(30),
                        Duration.ofMinutes(30),
                        Duration.ofMinutes(2),
                        true));
    }
}
