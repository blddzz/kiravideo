package io.github.kiravideo.infra.database;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

import java.util.function.Supplier;

@AutoConfiguration
public class PrimaryReadDefaults {
    @Bean
    @ConditionalOnMissingBean(PrimaryReads.class)
    PrimaryReads directPrimaryReads() {
        return new PrimaryReads() {
            @Override
            public <T> T read(String kind, Supplier<T> sql) {
                return sql.get();
            }
        };
    }
}
