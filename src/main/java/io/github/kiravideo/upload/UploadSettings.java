package io.github.kiravideo.upload;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("kiravideo.upload")
record UploadSettings(
        @DefaultValue("524288000") long maxBytes,
        @DefaultValue("8388608") long partBytes,
        @DefaultValue("24h") Duration lifetime,
        @DefaultValue("2m") Duration operationLease,
        @DefaultValue("10m") Duration partSignature) {

    UploadSettings {
        if (maxBytes <= 0
                || partBytes < 5L * 1024 * 1024
                || partBytes > 5L * 1024 * 1024 * 1024
                || Math.ceilDiv(maxBytes, partBytes) > 10_000
                || lifetime.toSeconds() <= 0
                || operationLease.toSeconds() <= 0
                || partSignature.toSeconds() <= 0
                || partSignature.compareTo(Duration.ofDays(7)) > 0) {
            throw new IllegalArgumentException("Invalid multipart upload settings");
        }
    }
}
