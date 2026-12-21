package io.github.kiravideo.infra.redis;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("kiravideo.video-bloom")
public record VideoBloomSettings(
        @DefaultValue("1000000") long capacity,
        @DefaultValue("0.001") double falseProbability,
        @DefaultValue("8388608") int maxBitmapBytes,
        @DefaultValue("1000") int batchSize,
        @DefaultValue("5m") Duration rebuildInterval,
        @DefaultValue("30m") Duration refreshInterval,
        @DefaultValue("2m") Duration buildTimeout,
        @DefaultValue("true") boolean rebuildEnabled) {
    public VideoBloomSettings {
        if (capacity < 1
                || !Double.isFinite(falseProbability)
                || falseProbability <= 0
                || falseProbability >= 1
                || maxBitmapBytes < 1024
                || maxBitmapBytes > 32 * 1024 * 1024
                || batchSize < 1
                || batchSize > 2000
                || rebuildInterval.compareTo(Duration.ofSeconds(30)) < 0
                || refreshInterval.compareTo(rebuildInterval) < 0
                || refreshInterval.compareTo(Duration.ofMinutes(45)) > 0
                || buildTimeout.isNegative()
                || buildTimeout.isZero()
                || buildTimeout.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("Invalid video Bloom capacity or rebuild budget");
        }
    }
}
