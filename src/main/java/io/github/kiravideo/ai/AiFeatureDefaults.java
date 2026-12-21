package io.github.kiravideo.ai;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

@AutoConfiguration
@Profile("!worker")
class AiFeatureDefaults {
    @Bean
    @ConditionalOnMissingBean(QuestionRateLimit.class)
    QuestionRateLimit hourlyQuotaOnly() {
        return () -> true;
    }
}
