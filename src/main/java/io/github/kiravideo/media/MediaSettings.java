package io.github.kiravideo.media;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("kiravideo.media")
record MediaSettings(
        @DefaultValue("ffmpeg") String ffmpeg,
        @DefaultValue("ffprobe") String ffprobe,
        @DefaultValue("20m") Duration transcodeTimeout,
        @DefaultValue("4") int outputUploadConcurrency,
        @DefaultValue("15m") Duration segmentSignature) {

    MediaSettings {
        if (transcodeTimeout.toSeconds() <= 0
                || outputUploadConcurrency < 1
                || outputUploadConcurrency > 16
                || segmentSignature.toSeconds() <= 0
                || segmentSignature.compareTo(Duration.ofDays(7)) > 0) {
            throw new IllegalArgumentException("Invalid media settings");
        }
    }
}
