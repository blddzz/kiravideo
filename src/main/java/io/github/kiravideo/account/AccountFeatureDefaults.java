package io.github.kiravideo.account;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

@AutoConfiguration
@Profile("!worker")
class AccountFeatureDefaults {
    @Bean
    @ConditionalOnMissingBean(SessionRevocations.class)
    SessionRevocations noSessionRevocations() {
        return new SessionRevocations() {};
    }

    @Bean
    @ConditionalOnMissingBean(SessionViewers.class)
    SessionViewers localSessionViewers(SessionRevocations revocations) {
        return session -> UserSessionLifecycle.watchLocalViewer(session, revocations);
    }
}
