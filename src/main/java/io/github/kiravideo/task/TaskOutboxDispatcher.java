package io.github.kiravideo.task;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

class TaskOutboxDispatcher implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(TaskOutboxDispatcher.class);
    private static final int MAX_BATCH = 32;

    private final ProcessingTasks tasks;
    private final TaskSettings settings;
    private final RabbitTemplate rabbit;
    private final MeterRegistry meters;
    private final AtomicBoolean dispatching = new AtomicBoolean();
    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(
                    Thread.ofPlatform().daemon().name("task-outbox-", 0).factory());

    TaskOutboxDispatcher(
            ProcessingTasks tasks,
            TaskSettings settings,
            RabbitTemplate rabbit,
            MeterRegistry meters) {
        this.tasks = tasks;
        this.settings = settings;
        this.rabbit = rabbit;
        this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${kiravideo.tasks.recovery-interval:2s}")
    public void recover() {
        tasks.recoverExpired();
        tasks.activateDueRetries();
    }

    @Scheduled(fixedDelayString = "${kiravideo.tasks.delivery-interval:500ms}")
    public void dispatch() {
        if (dispatching.compareAndSet(false, true)) {
            executor.execute(
                    () -> {
                        try {
                            drain();
                        } catch (RuntimeException e) {
                            log.warn(
                                    "Task delivery sweep stopped cause={}",
                                    e.getClass().getSimpleName());
                        } finally {
                            dispatching.set(false);
                        }
                    });
        }
    }

    private void drain() {
        for (int i = 0; i < MAX_BATCH && !Thread.currentThread().isInterrupted(); i++) {
            var claim = tasks.claimForDelivery();
            if (claim == null) {
                return;
            }
            boolean confirmed = publish(claim);
            boolean recorded = tasks.finishDelivery(claim, confirmed);
            meters.counter(
                            "kiravideo.tasks.delivery",
                            "outcome",
                            confirmed ? "confirmed" : (recorded ? "failed" : "stale"))
                    .increment();
        }
    }

    private boolean publish(TaskRepository.DeliveryClaim claim) {
        String routingKey =
                claim.type() == TaskType.TRANSCODE
                        ? TaskMessagingConfiguration.TRANSCODE
                        : TaskMessagingConfiguration.AI;
        var message =
                MessageBuilder.withBody(
                                TaskDeliveryMessage.encode(claim.taskId(), claim.deliveryRound()))
                        .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                        .build();
        var correlation = new CorrelationData(claim.token());
        try {
            rabbit.send(TaskMessagingConfiguration.TASK_EXCHANGE, routingKey, message, correlation);
            return correlation
                            .getFuture()
                            .get(
                                    TaskSettings.micros(settings.confirmTimeout()),
                                    TimeUnit.MICROSECONDS)
                            .ack()
                    && correlation.getReturned() == null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn(
                    "Task publish unconfirmed taskId={} round={} cause={}",
                    claim.taskId(),
                    claim.deliveryRound(),
                    e.getClass().getSimpleName());
        }
        return false;
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }
}
