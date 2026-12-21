package io.github.kiravideo.ai;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.net.URI;
import java.time.Duration;

@Validated
@ConfigurationProperties("kiravideo.ai")
record AiSettings(
        @DefaultValue("https://api.siliconflow.cn/v1") URI transcriptionBaseUrl,
        @DefaultValue("XingChenAGI/XingChenASR-V3.2-Ultra") String transcriptionModel,
        String transcriptionApiKey,
        @DefaultValue("3s") Duration connectTimeout,
        @DefaultValue("5m") Duration transcriptionTimeout,
        @DefaultValue("15s") Duration qdrantTimeout,
        @DefaultValue("http://127.0.0.1:6333") URI qdrantUrl,
        @DefaultValue("kiravideo_subtitles") @Pattern(regexp = "[A-Za-z0-9_-]{1,64}")
                String qdrantCollection,
        String qdrantApiKey,
        @DefaultValue("20") @Min(1) int hourlyQuestionLimit) {

    @Override
    public String toString() {
        return "AiSettings[transcriptionModel=%s, qdrantCollection=%s, hourlyQuestionLimit=%d]"
                .formatted(transcriptionModel, qdrantCollection, hourlyQuestionLimit);
    }
}
