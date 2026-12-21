package io.github.kiravideo.task;

import static org.mockito.Mockito.mock;

import io.github.kiravideo.infra.database.PrimaryReads;
import io.github.kiravideo.video.VideoLocks;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.support.JdbcTransactionManager;

import java.util.function.Supplier;

public final class TaskJdbcFixture implements AutoCloseable {
    private final EmbeddedDatabase database =
            new EmbeddedDatabaseBuilder()
                    .setType(EmbeddedDatabaseType.H2)
                    .generateUniqueName(true)
                    .build();
    public final JdbcClient jdbc = JdbcClient.create(database);
    public final JdbcTransactionManager transactions = new JdbcTransactionManager(database);
    public final ProcessingTasks tasks;
    final TaskRepository repository;

    public TaskJdbcFixture() {
        this(
                new PrimaryReads() {
                    @Override
                    public <T> T read(String kind, Supplier<T> sql) {
                        return sql.get();
                    }
                });
    }

    public TaskJdbcFixture(PrimaryReads reads) {
        jdbc.sql(
                        """
                CREATE TABLE processing_tasks (
                    id BIGINT PRIMARY KEY, video_id BIGINT NOT NULL,
                    task_type VARCHAR(40) NOT NULL, input_version BIGINT NOT NULL,
                    execution_id BIGINT NOT NULL, execution_status VARCHAR(20) NOT NULL,
                    lease_until TIMESTAMP(6)
                )
                """)
                .update();
        repository = new TaskRepository(jdbc, reads);
        tasks =
                new ProcessingTasks(
                        repository,
                        mock(VideoLocks.class),
                        mock(TaskSettings.class),
                        mock(ApplicationEventPublisher.class),
                        transactions);
    }

    @Override
    public void close() {
        database.shutdown();
    }
}
