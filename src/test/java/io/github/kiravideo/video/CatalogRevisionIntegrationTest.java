package io.github.kiravideo.video;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kiravideo.KiraVideoApplication;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Testcontainers(disabledWithoutDocker = true)
class CatalogRevisionIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @Test
    void publicationEditsAndDeletionStageOneRevisionAndDraftEditsStageNone() {
        try (var app =
                SpringApplication.run(
                        KiraVideoApplication.class,
                        "--server.port=0",
                        "--spring.profiles.active=api,video-cache",
                        "--kiravideo.video-bloom.enabled=false",
                        "--kiravideo.tasks.messaging-enabled=false",
                        "--kiravideo.upload.recovery-enabled=false",
                        "--kiravideo.media.cleanup-enabled=false",
                        "--kiravideo.ai.cleanup-enabled=false",
                        "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                        "--spring.datasource.username=" + MYSQL.getUsername(),
                        "--spring.datasource.password=" + MYSQL.getPassword())) {
            var jdbc = app.getBean(JdbcTemplate.class);
            var videos = app.getBean(VideoCommandService.class);
            jdbc.update(
                    "INSERT INTO users (id, username, password_hash) VALUES (1, 'catalog_owner', 'unused')");
            var draft = videos.create(1, "draft", "", null);
            videos.edit(draft.id(), 1, "edited draft", null);
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT COUNT(*) FROM catalog_cache_refresh_outbox",
                                    Integer.class))
                    .isZero();
            jdbc.update("UPDATE videos SET hls_prefix = 'hls/ready/' WHERE id = ?", draft.id());
            videos.changePublication(draft.id(), 1, true);
            assertThat(revision(jdbc, draft.id())).isEqualTo(1);
            videos.changePublication(draft.id(), 1, true);
            videos.edit(draft.id(), 1, "edited draft", null);
            assertThat(revision(jdbc, draft.id())).isEqualTo(1);
            videos.edit(draft.id(), 1, "published edit", null);
            assertThat(revision(jdbc, draft.id())).isEqualTo(2);
            videos.changePublication(draft.id(), 1, false);
            assertThat(revision(jdbc, draft.id())).isEqualTo(3);
            videos.changePublication(draft.id(), 1, true);
            assertThat(revision(jdbc, draft.id())).isEqualTo(4);
            videos.delete(draft.id(), 1);
            assertThat(revision(jdbc, draft.id())).isEqualTo(5);
        }
    }

    private static long revision(JdbcTemplate jdbc, long video) {
        return jdbc.queryForObject(
                "SELECT revision FROM catalog_cache_refresh_outbox WHERE video_id = ?",
                Long.class,
                video);
    }
}
