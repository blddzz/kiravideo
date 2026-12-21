package io.github.kiravideo.video;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.kiravideo.infra.database.PrimaryReadDefaults;
import io.github.kiravideo.infra.database.ReadReplicaJdbc;
import io.github.kiravideo.video.cache.VideoReadDefaults;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

class CatalogReplicaAdapterTest {

    @Test
    @SuppressWarnings("unchecked")
    void delegatesCatalogQueryToReplicaJdbcWithoutRecordingUnavailable() {
        var jdbc = h2CatalogJdbc();
        var replica = mock(ReadReplicaJdbc.class);
        when(replica.query(any(Function.class), any(Runnable.class)))
                .thenAnswer(
                        invocation -> {
                            Function<JdbcClient, CatalogPage> action = invocation.getArgument(0);
                            return Optional.ofNullable(action.apply(jdbc));
                        });
        var meters = new SimpleMeterRegistry();
        var adapter = new CatalogReplicaAdapter(replica, meters);

        var page = adapter.catalog(new CatalogQuery(null, "intro", true), true, true);

        assertThat(page).isPresent();
        assertThat(page.get().nextCursor()).isNull();
        assertThat(page.get().items())
                .singleElement()
                .satisfies(
                        item -> {
                            assertThat(item.id()).isEqualTo(101L);
                            assertThat(item.authorId()).isEqualTo(7L);
                            assertThat(item.title()).isEqualTo("Kira intro");
                            assertThat(item.status()).isEqualTo("PUBLISHED");
                            assertThat(item.sourceReady()).isTrue();
                            assertThat(item.hlsReady()).isTrue();
                            assertThat(item.subtitleReady()).isTrue();
                            assertThat(item.aiReady()).isTrue();
                            assertThat(item.questionsReady()).isTrue();
                        });
        assertThat(meters.find("kiravideo.video.replica").counter()).isNull();

        var withoutAi = adapter.catalog(new CatalogQuery(null, "intro", true), false, false);
        assertThat(withoutAi).isPresent();
        assertThat(withoutAi.get().items())
                .singleElement()
                .satisfies(
                        item -> {
                            assertThat(item.aiReady()).isFalse();
                            assertThat(item.questionsReady()).isFalse();
                        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void returnsEmptyAndIncrementsUnavailableMetricWhenReplicaQueryFails() {
        var replica = mock(ReadReplicaJdbc.class);
        when(replica.query(any(Function.class), any(Runnable.class)))
                .thenAnswer(
                        invocation -> {
                            Runnable onUnavailable = invocation.getArgument(1);
                            try {
                                throw new QueryTimeoutException("replica unavailable");
                            } catch (QueryTimeoutException ignored) {
                                onUnavailable.run();
                                return Optional.empty();
                            }
                        });
        var meters = new SimpleMeterRegistry();
        var adapter = new CatalogReplicaAdapter(replica, meters);

        var page = adapter.catalog(new CatalogQuery(null, "", false), true, false);

        assertThat(page).isEmpty();
        assertThat(
                        meters.get("kiravideo.video.replica")
                                .tag("outcome", "unavailable")
                                .counter()
                                .count())
                .isEqualTo(1.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void returnsEmptyWithoutIncrementingMetricWhenReplicaCircuitShortCircuits() {
        var replica = mock(ReadReplicaJdbc.class);
        when(replica.query(any(Function.class), any(Runnable.class))).thenReturn(Optional.empty());
        var meters = new SimpleMeterRegistry();
        var adapter = new CatalogReplicaAdapter(replica, meters);

        var page = adapter.catalog(new CatalogQuery(null, "", false), false, false);

        assertThat(page).isEmpty();
        assertThat(meters.find("kiravideo.video.replica").counter()).isNull();
    }

    @Test
    void registersAdapterOnlyWhenReadReplicaEnabledOutsideWorkerAndFallsBackToDefault() {
        var runner =
                new ApplicationContextRunner()
                        .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                        .withBean(ReadReplicaJdbc.class, () -> mock(ReadReplicaJdbc.class))
                        .withBean(VideoReadQueries.class, () -> mock(VideoReadQueries.class))
                        .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
                        .withUserConfiguration(CatalogReplicaAdapter.class)
                        .withConfiguration(
                                AutoConfigurations.of(
                                        PrimaryReadDefaults.class, VideoReadDefaults.class));

        runner.withPropertyValues(
                        "spring.profiles.active=api", "kiravideo.features.read-replica=true")
                .run(
                        context -> {
                            assertThat(context).hasSingleBean(CatalogReplica.class);
                            assertThat(context).hasSingleBean(CatalogReplicaAdapter.class);
                            assertThat(context.getBean(CatalogReplica.class))
                                    .isInstanceOf(CatalogReplicaAdapter.class);
                        });

        runner.withPropertyValues(
                        "spring.profiles.active=api", "kiravideo.features.read-replica=false")
                .run(
                        context -> {
                            assertThat(context).doesNotHaveBean(CatalogReplicaAdapter.class);
                            assertThat(context).hasSingleBean(CatalogReplica.class);
                            assertThat(
                                            context.getBean(CatalogReplica.class)
                                                    .catalog(
                                                            new CatalogQuery(null, "", false),
                                                            false,
                                                            false))
                                    .isEmpty();
                        });

        runner.withPropertyValues(
                        "spring.profiles.active=worker", "kiravideo.features.read-replica=true")
                .run(
                        context -> {
                            assertThat(context).doesNotHaveBean(CatalogReplicaAdapter.class);
                            assertThat(context).hasSingleBean(CatalogReplica.class);
                            assertThat(
                                            context.getBean(CatalogReplica.class)
                                                    .catalog(
                                                            new CatalogQuery(null, "", false),
                                                            false,
                                                            false))
                                    .isEmpty();
                        });
    }

    private static JdbcClient h2CatalogJdbc() {
        var dataSource =
                new DriverManagerDataSource(
                        "jdbc:h2:mem:replica_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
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

        var now = LocalDateTime.of(2026, 12, 7, 12, 0, 0);
        jdbc.sql("INSERT INTO video_subtitle_tracks (id, index_version) VALUES (501, 'v1')")
                .update();
        jdbc.sql("INSERT INTO video_ai_summary (track_id) VALUES (501)").update();
        jdbc.sql(
                        """
                        INSERT INTO videos (
                            id, author_id, title, description, status, source_upload_id,
                            hls_prefix, subtitle_state, current_subtitle_track_id,
                            created_at, updated_at, deleted_at
                        ) VALUES
                            (101, 7, 'Kira intro', 'welcome', 'PUBLISHED', 11,
                             'hls/101/', 'READY', 501, ?, ?, NULL),
                            (102, 7, 'Draft intro', 'hidden', 'DRAFT', 12,
                             'hls/102/', 'READY', 501, ?, ?, NULL),
                            (103, 7, 'Deleted intro', 'gone', 'PUBLISHED', 13,
                             'hls/103/', 'READY', 501, ?, ?, ?)
                        """)
                .params(now, now, now, now, now, now, now)
                .update();
        return jdbc;
    }
}
