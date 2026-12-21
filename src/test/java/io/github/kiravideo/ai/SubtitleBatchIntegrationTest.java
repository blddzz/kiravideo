package io.github.kiravideo.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kiravideo.task.TaskExecution;
import io.github.kiravideo.task.TaskType;
import io.github.kiravideo.video.VideoArtifactReferences;

import org.apache.ibatis.annotations.Mapper;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.SqlProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import javax.sql.DataSource;

@Testcontainers(disabledWithoutDocker = true)
class SubtitleBatchIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @Test
    void inserts513RowsInThreeStatementsAndRollsBackPartialBatchesAndPublishedVersions() {
        try (var context =
                SpringApplication.run(
                        Fixture.class,
                        "--spring.profiles.active=worker",
                        "--spring.main.keep-alive=false",
                        "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                        "--spring.datasource.username=" + MYSQL.getUsername(),
                        "--spring.datasource.password=" + MYSQL.getPassword())) {
            var jdbc = context.getBean(JdbcTemplate.class);
            var repository = context.getBean(SubtitleRepository.class);
            var statements = context.getBean(BatchStatements.class).count;
            var transaction =
                    new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
            jdbc.update(
                    "INSERT INTO users (id, username, password_hash) VALUES (1, 'batch_owner', 'unused')");
            jdbc.update(
                    "INSERT INTO videos (id, author_id, title, description) VALUES (11, 1, 'batch', '')");
            jdbc.update(
                    """
                    INSERT INTO processing_tasks (id, video_id, task_type, input_version)
                    VALUES (21, 11, 'TRANSCRIBE', 201), (22, 11, 'TRANSCRIBE', 202), (23, 11, 'TRANSCRIBE', 203)
                    """);
            var rows =
                    IntStream.range(0, 513)
                            .mapToObj(
                                    order ->
                                            new SubtitleRepository.RawSegment(
                                                    "subtitle-" + order,
                                                    order * 100L,
                                                    order * 100L + 90))
                            .toList();
            long original =
                    transaction.execute(
                            status -> repository.saveTranscription(execution(21), rows));
            assertThat(statements.get()).isEqualTo(3);
            assertThat(repository.segments(original)).hasSize(513);
            assertThat(
                            jdbc.queryForList(
                                    "SELECT segment_order FROM video_subtitle_segments ORDER BY segment_order",
                                    Integer.class))
                    .containsExactlyElementsOf(IntStream.range(0, 513).boxed().toList());

            // MySQL rejects the last batch after the first 512 rows were already inserted.
            var invalid = new ArrayList<>(rows.subList(0, 512));
            invalid.add(new SubtitleRepository.RawSegment("invalid range", 10, 1));
            assertThatThrownBy(
                            () ->
                                    transaction.execute(
                                            status ->
                                                    repository.saveTranscription(
                                                            execution(22), invalid)))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertOriginalOnly(jdbc, original);

            // A failure after version activation/downstream registration must undo all batches too.
            assertThatThrownBy(
                            () ->
                                    transaction.execute(
                                            status -> {
                                                long track =
                                                        repository.saveTranscription(
                                                                execution(23), rows);
                                                jdbc.update(
                                                        """
                        INSERT INTO processing_tasks (video_id, task_type, input_version)
                        VALUES (11, 'SUMMARIZE', ?), (11, 'INDEX_SUBTITLES', ?)
                        """,
                                                        track,
                                                        track);
                                                throw new IllegalStateException(
                                                        "simulate failed task result commit");
                                            }))
                    .isInstanceOf(IllegalStateException.class);
            assertOriginalOnly(jdbc, original);
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT COUNT(*) FROM processing_tasks WHERE task_type <> 'TRANSCRIBE'",
                                    Integer.class))
                    .isZero();
        }
    }

    private static TaskExecution execution(long id) {
        return new TaskExecution(id, 11, TaskType.TRANSCRIBE, id + 180, 1, 1, 1);
    }

    private static void assertOriginalOnly(JdbcTemplate jdbc, long original) {
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM video_subtitle_segments", Integer.class))
                .isEqualTo(513);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM video_subtitle_tracks", Integer.class))
                .isEqualTo(1);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT current_subtitle_track_id FROM videos WHERE id = 11",
                                Long.class))
                .isEqualTo(original);
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import({SubtitleRepository.class, SubtitleBatchWriter.class, VideoArtifactReferences.class})
    @MapperScan(
            basePackageClasses = {SubtitleRepository.class, VideoArtifactReferences.class},
            annotationClass = Mapper.class)
    static class Fixture {
        @Bean
        BatchStatements batchStatements() {
            return new BatchStatements();
        }

        @Bean
        JdbcClient jdbcClient(DataSource source, BatchStatements statements) {
            var counting =
                    new JdbcTemplate(source) {
                        @Override
                        public int update(PreparedStatementCreator statement) {
                            if (statement instanceof SqlProvider sql
                                    && sql.getSql()
                                            .startsWith("INSERT INTO video_subtitle_segments ")) {
                                statements.count.incrementAndGet();
                            }
                            return super.update(statement);
                        }
                    };
            return JdbcClient.create(counting);
        }
    }

    static class BatchStatements {
        final AtomicInteger count = new AtomicInteger();
    }
}
