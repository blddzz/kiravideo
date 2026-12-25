package io.github.kiravideo.video;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.kiravideo.infra.database.PrimaryReadBudget;
import io.github.kiravideo.infra.storage.ObjectStorage;
import io.github.kiravideo.video.VideoReadQueries.SnapshotLookup;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

class VideoPublicReadQueriesTest {

    @Test
    void publicSnapshotAndPublishedCustomCoverEnforceVisibilityAndNullableColumnsOnH2() {
        var jdbc = h2VideoJdbc();
        var queries = new VideoReadQueries(jdbc);

        var full = queries.publicSnapshot(101L, true, true);
        assertThat(full).containsInstanceOf(SnapshotLookup.PublishedRow.class);
        var snapshot = ((SnapshotLookup.PublishedRow) full.orElseThrow()).snapshot();
        assertThat(snapshot.view().id()).isEqualTo(101L);
        assertThat(snapshot.view().authorId()).isEqualTo(7L);
        assertThat(snapshot.view().title()).isEqualTo("Published with cover");
        assertThat(snapshot.view().aiReady()).isTrue();
        assertThat(snapshot.view().questionsReady()).isTrue();
        assertThat(snapshot.view().sourceReady()).isTrue();
        assertThat(snapshot.view().hlsReady()).isTrue();
        assertThat(snapshot.view().subtitleReady()).isTrue();
        assertThat(snapshot.sourceUploadId()).isEqualTo(11L);
        assertThat(snapshot.hlsPrefix()).isEqualTo("hls/101/");
        assertThat(snapshot.currentSubtitleTrackId()).isEqualTo(501L);
        assertThat(snapshot.generatedCoverReady()).isTrue();
        assertThat(snapshot.hasCustomCover()).isTrue();

        var disabledAi =
                ((SnapshotLookup.PublishedRow)
                                queries.publicSnapshot(101L, false, false).orElseThrow())
                        .snapshot();
        assertThat(disabledAi.view().aiReady()).isFalse();
        assertThat(disabledAi.view().questionsReady()).isFalse();

        var sparse =
                ((SnapshotLookup.PublishedRow)
                                queries.publicSnapshot(102L, true, true).orElseThrow())
                        .snapshot();
        assertThat(sparse.sourceUploadId()).isNull();
        assertThat(sparse.currentSubtitleTrackId()).isNull();
        assertThat(sparse.generatedCoverReady()).isFalse();
        assertThat(sparse.hasCustomCover()).isFalse();
        assertThat(sparse.view().sourceReady()).isFalse();
        assertThat(sparse.view().subtitleReady()).isFalse();
        assertThat(sparse.view().aiReady()).isFalse();
        assertThat(sparse.view().questionsReady()).isFalse();

        assertThat(queries.publicSnapshot(103L, true, true))
                .contains(new SnapshotLookup.DraftRow(9L));
        assertThat(queries.publicSnapshot(104L, true, true)).isEmpty();
        assertThat(queries.publicSnapshot(999L, true, true)).isEmpty();

        assertThat(queries.publishedCustomCover(101L))
                .hasValueSatisfying(
                        bytes ->
                                assertThat(new String(bytes, StandardCharsets.UTF_8))
                                        .isEqualTo("custom-101"));
        assertThat(queries.publishedCustomCover(102L)).isEmpty();
        assertThat(queries.publishedCustomCover(103L)).isEmpty();
        assertThat(queries.publishedCustomCover(104L)).isEmpty();
    }

    @Test
    void coversUseSnapshotForGeneratedCoversAndLiveVisibilityForCustomCovers() {
        var queries = mock(VideoQueryService.class);
        var readQueries = mock(VideoReadQueries.class);
        var customMapper = mock(VideoCustomCoverMapper.class);
        var storage = mock(ObjectStorage.class);
        var reads = new PrimaryReadBudget(new SimpleMeterRegistry(), 6, 10);
        var covers = new VideoCovers(queries, readQueries, customMapper, storage, reads);

        byte[] generated = "generated-jpeg".getBytes(StandardCharsets.UTF_8);
        when(queries.readable(1L, null))
                .thenReturn(
                        new ReadableVideo(
                                1L,
                                "hls/1/",
                                10L,
                                null,
                                "PENDING",
                                true,
                                false,
                                VideoAiReadiness.Status.NOT_READY));
        when(storage.open("hls/1/cover.jpg")).thenReturn(new ByteArrayInputStream(generated));
        assertThat(covers.read(1L, null)).isEqualTo(generated);
        verifyNoInteractions(readQueries, customMapper);

        byte[] custom = "custom-jpeg".getBytes(StandardCharsets.UTF_8);
        when(queries.readable(2L, 8L))
                .thenReturn(
                        new ReadableVideo(
                                2L,
                                "hls/2/",
                                11L,
                                null,
                                "PENDING",
                                true,
                                true,
                                VideoAiReadiness.Status.NOT_READY));
        when(readQueries.publishedCustomCover(2L)).thenReturn(Optional.of(custom));
        assertThat(covers.read(2L, 8L)).isEqualTo(custom);
        verifyNoInteractions(customMapper);

        when(queries.readable(3L, 8L))
                .thenReturn(
                        new ReadableVideo(
                                3L,
                                "hls/3/",
                                12L,
                                null,
                                "PENDING",
                                true,
                                true,
                                VideoAiReadiness.Status.NOT_READY));
        when(readQueries.publishedCustomCover(3L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> covers.read(3L, 8L))
                .isExactlyInstanceOf(ResponseStatusException.class)
                .hasMessage(VideoAccess.notFound().getMessage());
        verifyNoInteractions(customMapper);

        var authorCustom = new VideoCustomCoverRow();
        authorCustom.videoId = 4L;
        authorCustom.jpeg = "draft-jpeg".getBytes(StandardCharsets.UTF_8);
        when(queries.readable(4L, 7L))
                .thenReturn(
                        new ReadableVideo(4L, "hls/4/", 13L, null, "PENDING", true, false, null));
        when(customMapper.selectById(4L)).thenReturn(authorCustom);
        assertThat(covers.read(4L, 7L)).isEqualTo(authorCustom.jpeg);
        verify(customMapper).selectById(4L);
    }

    private static JdbcClient h2VideoJdbc() {
        var dataSource =
                new DriverManagerDataSource(
                        "jdbc:h2:mem:public_read_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                        "sa",
                        "");
        var jdbc = JdbcClient.create(dataSource);
        jdbc.sql(
                        """
                        CREATE TABLE videos (
                            id BIGINT PRIMARY KEY,
                            author_id BIGINT NOT NULL,
                            title VARCHAR(255) NOT NULL,
                            description VARCHAR(255) NOT NULL,
                            status VARCHAR(32) NOT NULL,
                            source_upload_id BIGINT,
                            hls_prefix VARCHAR(255),
                            generated_cover_ready BOOLEAN NOT NULL,
                            subtitle_state VARCHAR(32) NOT NULL,
                            current_subtitle_track_id BIGINT,
                            created_at TIMESTAMP NOT NULL,
                            updated_at TIMESTAMP NOT NULL,
                            deleted_at TIMESTAMP
                        )
                        """)
                .update();
        jdbc.sql(
                        """
                        CREATE TABLE video_subtitle_tracks (
                            id BIGINT PRIMARY KEY,
                            index_version VARCHAR(64)
                        )
                        """)
                .update();
        jdbc.sql("CREATE TABLE video_ai_summary (track_id BIGINT PRIMARY KEY)").update();
        jdbc.sql(
                        """
                        CREATE TABLE video_custom_covers (
                            video_id BIGINT PRIMARY KEY,
                            jpeg BLOB NOT NULL
                        )
                        """)
                .update();

        var now = LocalDateTime.of(2026, 12, 22, 12, 0, 0);
        jdbc.sql("INSERT INTO video_subtitle_tracks (id, index_version) VALUES (501, 'v1')")
                .update();
        jdbc.sql("INSERT INTO video_ai_summary (track_id) VALUES (501)").update();
        jdbc.sql(
                        """
                        INSERT INTO videos (
                            id, author_id, title, description, status, source_upload_id,
                            hls_prefix, generated_cover_ready, subtitle_state,
                            current_subtitle_track_id, created_at, updated_at, deleted_at
                        ) VALUES
                            (101, 7, 'Published with cover', 'desc', 'PUBLISHED', 11,
                             'hls/101/', TRUE, 'READY', 501, ?, ?, NULL),
                            (102, 7, 'Published sparse', '', 'PUBLISHED', NULL,
                             'hls/102/', FALSE, 'PENDING', NULL, ?, ?, NULL),
                            (103, 9, 'Draft video', 'secret', 'DRAFT', 13,
                             'hls/103/', TRUE, 'READY', 501, ?, ?, NULL),
                            (104, 7, 'Deleted video', 'gone', 'PUBLISHED', 14,
                             'hls/104/', TRUE, 'READY', 501, ?, ?, ?)
                        """)
                .params(now, now, now, now, now, now, now, now, now)
                .update();
        jdbc.sql(
                        "INSERT INTO video_custom_covers (video_id, jpeg) VALUES (101, ?), (103, ?), (104, ?)")
                .params(
                        "custom-101".getBytes(StandardCharsets.UTF_8),
                        "custom-103".getBytes(StandardCharsets.UTF_8),
                        "custom-104".getBytes(StandardCharsets.UTF_8))
                .update();
        return jdbc;
    }
}
