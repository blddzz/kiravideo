package io.github.kiravideo.media;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("kiravideo.media")
public record MediaLimits(@DefaultValue("30m") Duration maxDuration) {
    public MediaLimits {
        if (maxDuration.toSeconds() <= 0) {
            throw new IllegalArgumentException(
                    "Maximum media duration must be at least one second");
        }
    }
}
