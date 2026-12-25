package io.github.kiravideo.video.cache;

import io.github.kiravideo.infra.database.PrimaryReads;
import io.github.kiravideo.video.CatalogReplica;
import io.github.kiravideo.video.VideoAiReadiness;
import io.github.kiravideo.video.VideoReadQueries;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

import tools.jackson.databind.json.JsonMapper;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;

@AutoConfiguration
public class VideoReadDefaults {
    @Bean
    @ConditionalOnMissingBean(VideoIdAdmission.class)
    VideoIdAdmission unfilteredVideoIds() {
        return new VideoIdAdmission() {};
    }

    @Bean
    @ConditionalOnMissingBean(VideoAiReadiness.class)
    VideoAiReadiness unavailableReadiness() {
        return new VideoAiReadiness() {
            @Override
            public Status get(long trackId) {
                return Status.NOT_READY;
            }

            @Override
            public Map<Long, Status> getAll(Collection<Long> trackIds) {
                return Map.of();
            }

            @Override
            public boolean enabled() {
                return false;
            }
        };
    }

    @Bean
    @Profile("!worker")
    @ConditionalOnMissingBean(PublicVideoDetails.class)
    PublicVideoDetails uncachedVideoDetails() {
        return (id, guest, load) -> PublicVideoDetails.Status.BYPASS;
    }

    @Bean
    @Profile("!worker")
    @ConditionalOnMissingBean(CatalogResponses.class)
    CatalogResponses uncachedCatalogResponses(
            VideoReadQueries queries, PrimaryReads reads, VideoAiReadiness ai, JsonMapper json) {
        return (query, paged) -> {
            var page =
                    reads.read(
                            "catalog",
                            () -> queries.catalog(query, ai.enabled(), ai.questionsAvailable()));
            return json.writeValueAsBytes(paged ? page : page.items());
        };
    }

    @Bean
    @ConditionalOnMissingBean(CatalogReplica.class)
    CatalogReplica unavailableCatalogReplica() {
        return (query, ai, questions) -> Optional.empty();
    }
}
