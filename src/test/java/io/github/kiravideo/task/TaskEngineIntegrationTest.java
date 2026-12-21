package io.github.kiravideo.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.github.kiravideo.infra.database.PrimaryReadDefaults;
import io.github.kiravideo.video.VideoDeleted;
import io.github.kiravideo.video.VideoLocks;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

@Testcontainers(disabledWithoutDocker = true)
class TaskEngineIntegrationTest {

    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4.3.7-management");

    private static final long SOURCE_UPLOAD = 91L;
    private static final long VIDEO_ID = 11L;

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(dataSource()).target("3").load().migrate();
    }

    @BeforeEach
    void resetDatabase() {
        var jdbc = new JdbcTemplate(dataSource());
        jdbc.update("DELETE FROM processing_tasks");
        jdbc.update("DELETE FROM videos");
        jdbc.update("DELETE FROM users");
        jdbc.update(
                "INSERT INTO users (id, username, password_hash) VALUES (1, 'task-user', 'test-hash')");
        jdbc.update(
                """
                INSERT INTO videos (id, author_id, title, description, source_upload_id)
                VALUES (?, 1, 'original', '', ?)
                """,
                VIDEO_ID,
                SOURCE_UPLOAD);
    }

    @Test
    void claimsAndRecoversUsingDeliveryRoundAndExecutionLease() throws Exception {
        try (var app = context("worker", false)) {
            var tasks = app.getBean(ProcessingTasks.class);
            var jdbc = app.getBean(JdbcTemplate.class);
            var tx = transaction(app);

            tx.executeWithoutResult(
                    status -> {
                        tasks.registerInitial(VIDEO_ID, SOURCE_UPLOAD);
                        tasks.registerInitial(VIDEO_ID, SOURCE_UPLOAD);
                    });
            assertThat(tasks.statusForVideo(VIDEO_ID)).hasSize(2);
            var firstDelivery = tasks.claimForDelivery();
            assertThat(firstDelivery).isNotNull();
            assertThat(firstDelivery.deliveryRound()).isEqualTo(1);
            assertThat(tasks.claimForExecution(firstDelivery.taskId(), 2, "wrong-round")).isNull();

            try (var pool = Executors.newFixedThreadPool(2)) {
                var start = new CountDownLatch(1);
                var first =
                        CompletableFuture.supplyAsync(
                                () -> raceClaim(tasks, start, firstDelivery, "one"), pool);
                var second =
                        CompletableFuture.supplyAsync(
                                () -> raceClaim(tasks, start, firstDelivery, "two"), pool);
                start.countDown();
                var one = first.get(5, TimeUnit.SECONDS);
                var two = second.get(5, TimeUnit.SECONDS);
                assertThat(one == null).isNotEqualTo(two == null);
                var winner = one == null ? two : one;
                assertThat(winner.attempt()).isEqualTo(1);

                expireLease(jdbc, winner);
                assertThat(tasks.renew(winner)).isFalse();
                assertThat(
                                tasks.commit(
                                        winner,
                                        () -> {
                                            throw new AssertionError("stale handler called");
                                        }))
                        .isFalse();
                tasks.recoverExpired();
                tasks.activateDueRetries();
                assertThat(tasks.finishDelivery(firstDelivery, true)).isFalse();
                assertThat(tasks.claimForExecution(winner.taskId(), 1, "old-delivery")).isNull();

                var retry = tasks.claimForExecution(winner.taskId(), 2, "retry");
                assertThat(retry).isNotNull();
                assertThat(retry.executionId()).isGreaterThan(winner.executionId());
                assertThat(retry.attempt()).isEqualTo(2);
                assertThat(tasks.renew(retry)).isTrue();
                assertThatThrownBy(
                                () ->
                                        tasks.commit(
                                                retry,
                                                () -> {
                                                    jdbc.update(
                                                            "UPDATE videos SET title = 'must roll back' WHERE id = ?",
                                                            VIDEO_ID);
                                                    expireLease(jdbc, retry);
                                                }))
                        .isInstanceOf(ProcessingTasks.ExpiredTaskCommit.class);
                assertThat(title(jdbc)).isEqualTo("original");
                assertThat(
                                tasks.commit(
                                        retry,
                                        TaskResult.withReference(
                                                "verified-artifact",
                                                () ->
                                                        jdbc.update(
                                                                "UPDATE videos SET title = 'success' WHERE id = ?",
                                                                VIDEO_ID))))
                        .isTrue();
                assertThat(title(jdbc)).isEqualTo("success");
                assertThat(
                                jdbc.queryForObject(
                                        "SELECT result_ref FROM processing_tasks WHERE id = ?",
                                        String.class,
                                        retry.taskId()))
                        .isEqualTo("verified-artifact");
            }
        }
    }

    @Test
    void deliveryClaimsAreFencedAndDeletionCancelsWorkInTheSameTransaction() {
        try (var app = context("worker", false)) {
            var tasks = app.getBean(ProcessingTasks.class);
            var jdbc = app.getBean(JdbcTemplate.class);
            var tx = transaction(app);
            tx.executeWithoutResult(status -> tasks.registerInitial(VIDEO_ID, SOURCE_UPLOAD));
            var initial = tasks.claimForDelivery();
            jdbc.update(
                    """
                    UPDATE processing_tasks SET delivery_available_at = TIMESTAMPADD(SECOND, -1, CURRENT_TIMESTAMP(6))
                    WHERE id = ?
                    """,
                    initial.taskId());
            var reclaimed = tasks.claimForDelivery();
            assertThat(reclaimed.taskId()).isEqualTo(initial.taskId());
            assertThat(reclaimed.token()).isNotEqualTo(initial.token());
            assertThat(tasks.finishDelivery(initial, true)).isFalse();
            assertThat(tasks.finishDelivery(reclaimed, false)).isTrue();
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT delivery_failures FROM processing_tasks WHERE id = ?",
                                    Integer.class,
                                    reclaimed.taskId()))
                    .isEqualTo(2);
            var claimed =
                    tasks.claimForExecution(
                            initial.taskId(), initial.deliveryRound(), "deleting-test");

            tx.executeWithoutResult(
                    status -> {
                        jdbc.update(
                                "UPDATE videos SET deleted_at = CURRENT_TIMESTAMP(6) WHERE id = ?",
                                VIDEO_ID);
                        app.publishEvent(new VideoDeleted(VIDEO_ID));
                        assertThat(tasks.statusForVideo(VIDEO_ID))
                                .extracting(TaskStatus::status)
                                .containsOnly(TaskExecutionStatus.CANCELLED);
                        status.setRollbackOnly();
                    });
            assertThat(tasks.statusForVideo(VIDEO_ID))
                    .extracting(TaskStatus::status)
                    .containsExactlyInAnyOrder(
                            TaskExecutionStatus.PENDING, TaskExecutionStatus.RUNNING);

            tx.executeWithoutResult(
                    status -> {
                        jdbc.update(
                                "UPDATE videos SET deleted_at = CURRENT_TIMESTAMP(6) WHERE id = ?",
                                VIDEO_ID);
                        app.publishEvent(new VideoDeleted(VIDEO_ID));
                    });
            assertThat(tasks.statusForVideo(VIDEO_ID))
                    .extracting(TaskStatus::status)
                    .containsOnly(TaskExecutionStatus.CANCELLED);
            assertThat(
                            tasks.commit(
                                    claimed,
                                    () -> {
                                        throw new AssertionError("cancelled handler called");
                                    }))
                    .isFalse();
        }
    }

    @Test
    void transcriptionResultAndFollowupsCommitTogetherAndOldTrackCannotPublish() {
        try (var app = context("worker", false)) {
            var tasks = app.getBean(ProcessingTasks.class);
            var jdbc = app.getBean(JdbcTemplate.class);
            transaction(app)
                    .executeWithoutResult(status -> tasks.registerInitial(VIDEO_ID, SOURCE_UPLOAD));
            long transcriptionId = taskId(jdbc, TaskType.TRANSCRIBE);
            var transcription = tasks.claimForExecution(transcriptionId, 1, "transcription");
            assertThatThrownBy(
                            () ->
                                    tasks.commit(
                                            transcription,
                                            () -> {
                                                jdbc.update(
                                                        "UPDATE videos SET current_subtitle_track_id = 21 WHERE id = ?",
                                                        VIDEO_ID);
                                                tasks.registerSubtitleFollowups(VIDEO_ID, 21);
                                                throw new IllegalStateException(
                                                        "simulated result rollback");
                                            }))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(tasks.statusForVideo(VIDEO_ID)).hasSize(2);
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT current_subtitle_track_id FROM videos WHERE id = ?",
                                    Long.class,
                                    VIDEO_ID))
                    .isNull();

            assertThat(
                            tasks.commit(
                                    transcription,
                                    () -> {
                                        jdbc.update(
                                                "UPDATE videos SET current_subtitle_track_id = 21 WHERE id = ?",
                                                VIDEO_ID);
                                        tasks.registerSubtitleFollowups(VIDEO_ID, 21);
                                        tasks.registerSubtitleFollowups(VIDEO_ID, 21);
                                    }))
                    .isTrue();
            assertThat(tasks.statusForVideo(VIDEO_ID))
                    .extracting(TaskStatus::type)
                    .containsExactly(
                            TaskType.TRANSCODE,
                            TaskType.TRANSCRIBE,
                            TaskType.SUMMARIZE,
                            TaskType.INDEX_SUBTITLES);

            long indexId = taskId(jdbc, TaskType.INDEX_SUBTITLES);
            var index = tasks.claimForExecution(indexId, 1, "index");
            assertThat(index.inputVersion()).isEqualTo(21);
            jdbc.update("UPDATE videos SET current_subtitle_track_id = 22 WHERE id = ?", VIDEO_ID);
            assertThat(
                            tasks.commit(
                                    index,
                                    () -> {
                                        throw new AssertionError("superseded index handler called");
                                    }))
                    .isFalse();
        }
    }

    @Test
    void publishesToBothWorkerLanesAndRelaysCommittedStatusToApi() {
        try (var api = context("api", true);
                var worker = context("worker", true)) {
            var tasks = api.getBean(ProcessingTasks.class);
            var jdbc = api.getBean(JdbcTemplate.class);
            var hints = api.getBean(StatusHints.class).videos;
            var broker = api.getBean(RabbitAdmin.class);
            // Wait until the worker has finished declaring its topology before deliberately
            // removing a route.
            await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(
                            () -> {
                                assertThat(
                                                broker.getQueueInfo(
                                                                TaskMessagingConfiguration
                                                                        .TRANSCODE_QUEUE)
                                                        .getConsumerCount())
                                        .isPositive();
                                assertThat(
                                                broker.getQueueInfo(
                                                                TaskMessagingConfiguration.AI_QUEUE)
                                                        .getConsumerCount())
                                        .isPositive();
                            });
            var aiBinding =
                    new Binding(
                            TaskMessagingConfiguration.AI_QUEUE,
                            Binding.DestinationType.QUEUE,
                            TaskMessagingConfiguration.TASK_EXCHANGE,
                            TaskMessagingConfiguration.AI,
                            null);
            broker.removeBinding(aiBinding);
            transaction(api)
                    .executeWithoutResult(status -> tasks.registerInitial(VIDEO_ID, SOURCE_UPLOAD));
            var dispatcher = worker.getBean(TaskOutboxDispatcher.class);
            dispatcher.dispatch();

            long transcriptionId = taskId(jdbc, TaskType.TRANSCRIBE);
            await().atMost(Duration.ofSeconds(10))
                    .untilAsserted(
                            () ->
                                    assertThat(
                                                    jdbc.queryForObject(
                                                            "SELECT delivery_failures FROM processing_tasks WHERE id = ?",
                                                            Integer.class,
                                                            transcriptionId))
                                            .isPositive());
            assertThat(tasks.statusForVideo(VIDEO_ID))
                    .anySatisfy(
                            task -> {
                                assertThat(task.id()).isEqualTo(transcriptionId);
                                assertThat(task.status()).isEqualTo(TaskExecutionStatus.PENDING);
                                assertThat(task.attempt()).isZero();
                            });

            broker.declareBinding(aiBinding);
            await().atMost(Duration.ofSeconds(15))
                    .untilAsserted(
                            () -> {
                                dispatcher.dispatch();
                                assertThat(tasks.statusForVideo(VIDEO_ID))
                                        .extracting(TaskStatus::status)
                                        .containsExactly(
                                                TaskExecutionStatus.SUCCEEDED,
                                                TaskExecutionStatus.FAILED);
                            });
            await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(
                            () ->
                                    assertThat(hints.stream().filter(id -> id == VIDEO_ID).count())
                                            .isGreaterThan(1));
            assertThat(tasks.statusForVideo(VIDEO_ID))
                    .anySatisfy(
                            task -> {
                                assertThat(task.type()).isEqualTo(TaskType.TRANSCRIBE);
                                assertThat(task.error()).isEqualTo("NO_MEDIA");
                            });
        }
    }

    private long taskId(JdbcTemplate jdbc, TaskType type) {
        return jdbc.queryForObject(
                "SELECT id FROM processing_tasks WHERE video_id = ? AND task_type = ?",
                Long.class,
                VIDEO_ID,
                type.name());
    }

    @Test
    void takesOverAfterAWorkerProcessIsKilled(@TempDir Path temp) throws Exception {
        try (var api = context("api", true)) {
            var jdbc = api.getBean(JdbcTemplate.class);
            var tasks = api.getBean(ProcessingTasks.class);
            var ready = temp.resolve("claimed");
            var args = temp.resolve("worker.args");
            Files.writeString(
                    args,
                    "-cp\n\""
                            + System.getProperty("surefire.test.class.path").replace('\\', '/')
                            + "\"\n"
                            + CrashWorker.class.getName()
                            + "\n");
            var process =
                    new ProcessBuilder(
                                    Path.of(System.getProperty("java.home"), "bin", "java")
                                            .toString(),
                                    "@" + args)
                            .redirectErrorStream(true)
                            .redirectOutput(temp.resolve("worker.log").toFile());
            var env = process.environment();
            env.put("TEST_WORKER_MARKER", ready.toString());
            env.put("TEST_WORKER_JDBC_URL", MYSQL.getJdbcUrl());
            env.put("TEST_WORKER_JDBC_USER", MYSQL.getUsername());
            env.put("TEST_WORKER_JDBC_PASSWORD", MYSQL.getPassword());
            env.put("TEST_WORKER_AMQP_HOST", RABBIT.getHost());
            env.put("TEST_WORKER_AMQP_PORT", Integer.toString(RABBIT.getAmqpPort()));
            env.put("TEST_WORKER_AMQP_USER", RABBIT.getAdminUsername());
            env.put("TEST_WORKER_AMQP_PASSWORD", RABBIT.getAdminPassword());
            var child = process.start();
            try {
                jdbc.update(
                        "INSERT INTO processing_tasks (video_id, task_type, input_version) VALUES (?, 'TRANSCODE', ?)",
                        VIDEO_ID,
                        SOURCE_UPLOAD);
                var claim = tasks.claimForDelivery();
                api.getBean(RabbitTemplate.class)
                        .convertAndSend(
                                TaskMessagingConfiguration.TASK_EXCHANGE,
                                TaskMessagingConfiguration.TRANSCODE,
                                claim.taskId() + ":" + claim.deliveryRound());
                tasks.finishDelivery(claim, true);
                await().atMost(Duration.ofSeconds(20))
                        .until(() -> Files.exists(ready) || !child.isAlive());
                assertThat(Files.exists(ready)).isTrue();
                long firstId =
                        jdbc.queryForObject(
                                "SELECT execution_id FROM processing_tasks WHERE id = ?",
                                Long.class,
                                claim.taskId());
                try (var replacement = context("worker", true)) {
                    var dispatcher = replacement.getBean(TaskOutboxDispatcher.class);
                    long start = System.nanoTime();
                    assertThat(child.destroyForcibly().waitFor(10, TimeUnit.SECONDS)).isTrue();
                    await().atMost(Duration.ofSeconds(12))
                            .pollInterval(Duration.ofMillis(50))
                            .untilAsserted(
                                    () -> {
                                        dispatcher.recover();
                                        dispatcher.dispatch();
                                        assertThat(tasks.statusForVideo(VIDEO_ID))
                                                .singleElement()
                                                .satisfies(
                                                        status -> {
                                                            assertThat(status.status())
                                                                    .isEqualTo(
                                                                            TaskExecutionStatus
                                                                                    .SUCCEEDED);
                                                            assertThat(status.attempt())
                                                                    .isEqualTo(2);
                                                        });
                                    });
                    assertThat(
                                    jdbc.queryForObject(
                                            "SELECT execution_id FROM processing_tasks WHERE id = ?",
                                            Long.class,
                                            claim.taskId()))
                            .isGreaterThan(firstId);
                    System.out.printf(
                            "Worker experiment: killed after ACK, second execution completed in %d ms (2 s test lease).%n",
                            Duration.ofNanos(System.nanoTime() - start).toMillis());
                }
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
                }
            }
        }
    }

    public static class CrashWorker {
        public static void main(String[] args) throws InterruptedException {
            try (var worker = new TaskEngineIntegrationTest().context("worker", true)) {
                new CountDownLatch(1).await();
            }
        }
    }

    @Test
    void brokerOutageRetainsTasksAndTwoWorkersDrainTheBacklog() throws Exception {
        try (var first = context("worker", true)) {
            var jdbc = first.getBean(JdbcTemplate.class);
            var dispatch = first.getBean(TaskOutboxDispatcher.class);
            assertThat(RABBIT.execInContainer("rabbitmqctl", "stop_app").getExitCode()).isZero();
            try {
                seedBacklog(jdbc);
                dispatch.dispatch();
                await().atMost(Duration.ofSeconds(12))
                        .untilAsserted(
                                () ->
                                        assertThat(
                                                        jdbc.queryForObject(
                                                                "SELECT SUM(delivery_failures) FROM processing_tasks",
                                                                Integer.class))
                                                .isPositive());
                assertThat(
                                jdbc.queryForObject(
                                        "SELECT COUNT(*) FROM processing_tasks WHERE execution_status = 'PENDING'",
                                        Integer.class))
                        .isEqualTo(12);
            } finally {
                assertThat(RABBIT.execInContainer("rabbitmqctl", "start_app").getExitCode())
                        .isZero();
            }
            long recovered = drain(jdbc, dispatch);
            jdbc.update("DELETE FROM processing_tasks");
            seedBacklog(jdbc);
            long one = drain(jdbc, dispatch);
            try (var second = context("worker", true)) {
                jdbc.update("DELETE FROM processing_tasks");
                seedBacklog(jdbc);
                long two = drain(jdbc, dispatch);
                assertThat(
                                jdbc.queryForObject(
                                        "SELECT COUNT(DISTINCT worker_id) FROM processing_tasks",
                                        Integer.class))
                        .isEqualTo(2);
                System.out.printf(
                        "RabbitMQ experiment: 12 recovered after broker restart in %d ms; backlog drain 1 worker %d ms, 2 workers %d ms.%n",
                        recovered, one, two);
            }
        }
    }

    private void seedBacklog(JdbcTemplate jdbc) {
        for (int version = 100; version < 112; version++) {
            jdbc.update(
                    """
                    INSERT INTO videos (id, author_id, title, description, source_upload_id)
                    VALUES (?, 1, 'backlog fixture', '', ?) ON DUPLICATE KEY UPDATE id = id
                    """,
                    version,
                    version);
            jdbc.update(
                    "INSERT INTO processing_tasks (video_id, task_type, input_version) VALUES (?, 'TRANSCODE', ?)",
                    version,
                    version);
        }
    }

    private long drain(JdbcTemplate jdbc, TaskOutboxDispatcher dispatcher) {
        long start = System.nanoTime();
        await().atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofMillis(50))
                .untilAsserted(
                        () -> {
                            dispatcher.dispatch();
                            assertThat(
                                            jdbc.queryForObject(
                                                    "SELECT COUNT(*) FROM processing_tasks WHERE execution_status = 'SUCCEEDED'",
                                                    Integer.class))
                                    .isEqualTo(12);
                        });
        return Duration.ofNanos(System.nanoTime() - start).toMillis();
    }

    private TaskExecution raceClaim(
            ProcessingTasks tasks,
            CountDownLatch start,
            TaskRepository.DeliveryClaim claim,
            String workerId) {
        try {
            start.await();
            return tasks.claimForExecution(claim.taskId(), claim.deliveryRound(), workerId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void expireLease(JdbcTemplate jdbc, TaskExecution execution) {
        jdbc.update(
                """
                UPDATE processing_tasks SET lease_until = TIMESTAMPADD(SECOND, -1, CURRENT_TIMESTAMP(6))
                WHERE id = ?
                """,
                execution.taskId());
    }

    private String title(JdbcTemplate jdbc) {
        return jdbc.queryForObject("SELECT title FROM videos WHERE id = ?", String.class, VIDEO_ID);
    }

    private AnnotationConfigApplicationContext context(String role, boolean messaging) {
        var app = new AnnotationConfigApplicationContext();
        app.getEnvironment().setActiveProfiles(role);
        TestPropertySourceUtils.addInlinedPropertiesToEnvironment(
                app,
                "kiravideo.features.task-messaging=" + messaging,
                "kiravideo.tasks.execution-retry-delays=0ms",
                "kiravideo.tasks.delivery-retry-delay=0ms");
        if (System.getenv("TEST_WORKER_MARKER") != null) {
            TestPropertySourceUtils.addInlinedPropertiesToEnvironment(
                    app, "kiravideo.tasks.lease=2s", "kiravideo.tasks.renewal-interval=300ms");
        }
        app.register(
                DatabaseConfig.class,
                ProcessingTasks.class,
                TaskRepository.class,
                VideoLocks.class,
                PrimaryReadDefaults.class);
        if (messaging) {
            app.register(BrokerConfig.class, TaskMessagingConfiguration.class);
        }
        app.refresh();
        return app;
    }

    private static DriverManagerDataSource dataSource() {
        if (System.getenv("TEST_WORKER_JDBC_URL") != null) {
            return new DriverManagerDataSource(
                    System.getenv("TEST_WORKER_JDBC_URL"),
                    System.getenv("TEST_WORKER_JDBC_USER"),
                    System.getenv("TEST_WORKER_JDBC_PASSWORD"));
        }
        return new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    private TransactionTemplate transaction(AnnotationConfigApplicationContext app) {
        return new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class DatabaseConfig {
        @Bean
        DriverManagerDataSource testDataSource() {
            return dataSource();
        }

        @Bean
        JdbcTemplate jdbc(DriverManagerDataSource source) {
            return new JdbcTemplate(source);
        }

        @Bean
        JdbcClient jdbcClient(JdbcTemplate jdbc) {
            return JdbcClient.create(jdbc);
        }

        @Bean
        DataSourceTransactionManager taskTransactions(DriverManagerDataSource source) {
            return new DataSourceTransactionManager(source);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class BrokerConfig {
        @Bean
        CachingConnectionFactory rabbitConnectionFactory() {
            String childHost = System.getenv("TEST_WORKER_AMQP_HOST");
            var factory =
                    childHost == null
                            ? new CachingConnectionFactory(RABBIT.getHost(), RABBIT.getAmqpPort())
                            : new CachingConnectionFactory(
                                    childHost,
                                    Integer.parseInt(System.getenv("TEST_WORKER_AMQP_PORT")));
            factory.setUsername(
                    childHost == null
                            ? RABBIT.getAdminUsername()
                            : System.getenv("TEST_WORKER_AMQP_USER"));
            factory.setPassword(
                    childHost == null
                            ? RABBIT.getAdminPassword()
                            : System.getenv("TEST_WORKER_AMQP_PASSWORD"));
            factory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
            factory.setPublisherReturns(true);
            return factory;
        }

        @Bean
        RabbitAdmin rabbitAdmin(CachingConnectionFactory connection) {
            return new RabbitAdmin(connection);
        }

        @Bean
        RabbitTemplate rabbitTemplate(CachingConnectionFactory connection) {
            var template = new RabbitTemplate(connection);
            template.setMandatory(true);
            return template;
        }

        @Bean
        SimpleMeterRegistry meters() {
            return new SimpleMeterRegistry();
        }

        @Bean
        StatusHints hints() {
            return new StatusHints();
        }

        @Bean
        TaskHandler transcoder() {
            return new TaskHandler() {
                @Override
                public TaskType type() {
                    return TaskType.TRANSCODE;
                }

                @Override
                public TaskResult execute(TaskExecution execution) throws Exception {
                    String marker = System.getenv("TEST_WORKER_MARKER");
                    if (marker != null) {
                        Files.writeString(Path.of(marker), "acknowledged");
                        new CountDownLatch(1).await();
                    }
                    if (execution.inputVersion() >= 100) {
                        Thread.sleep(100);
                    }
                    return () -> {};
                }
            };
        }

        @Bean
        TaskHandler transcriber() {
            return new TaskHandler() {
                @Override
                public TaskType type() {
                    return TaskType.TRANSCRIBE;
                }

                @Override
                public TaskResult execute(TaskExecution execution) throws PermanentTaskFailure {
                    throw new PermanentTaskFailure("NO_MEDIA");
                }
            };
        }
    }

    static class StatusHints {
        private final LinkedBlockingQueue<Long> videos = new LinkedBlockingQueue<>();

        @EventListener
        public void receive(VideoStatusChanged event) {
            videos.add(event.videoId());
        }
    }
}
