package io.github.kiravideo.upload;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

@AutoConfiguration
@Profile("!worker")
class UploadFeatureDefaults {
    @Bean
    @ConditionalOnMissingBean(UploadProgressCache.class)
    UploadProgressCache uncachedUploadProgress() {
        return new UploadProgressCache() {};
    }
}
