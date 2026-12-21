package io.github.kiravideo.task;

import com.rabbitmq.client.Channel;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;

import java.io.IOException;
import java.util.EnumMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

class TaskWorker {

    private static final Logger log = LoggerFactory.getLogger(TaskWorker.class);

    private final ProcessingTasks tasks;
    private final TaskSettings settings;
    private final ScheduledExecutorService renewals;
    private final MeterRegistry meters;
    private final EnumMap<TaskType, TaskHandler> handlers = new EnumMap<>(TaskType.class);
    private final String workerId = UUID.randomUUID().toString();

    TaskWorker(
            ProcessingTasks tasks,
            TaskSettings settings,
            ScheduledExecutorService renewals,
            MeterRegistry meters,
            List<TaskHandler> handlers) {
        this.tasks = tasks;
        this.settings = settings;
        this.renewals = renewals;
        this.meters = meters;
        for (var handler : handlers) {
            if (this.handlers.putIfAbsent(handler.type(), handler) != null) {
                throw new IllegalArgumentException("Duplicate task handler for " + handler.type());
            }
        }
    }

    void consume(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        var delivery = TaskDeliveryMessage.decode(message.getBody());
        if (delivery.isEmpty()) {
            channel.basicReject(tag, false);
            return;
        }
        long taskId = delivery.get().taskId();
        int round = delivery.get().deliveryRound();

        TaskExecution execution;
        try {
            execution = tasks.claimForExecution(taskId, round, workerId);
        } catch (DataAccessException | TransactionException e) {
            log.warn(
                    "Task claim failed; requeueing taskId={} round={} cause={}",
                    taskId,
                    round,
                    e.getClass().getSimpleName());
            channel.basicNack(tag, false, true);
            return;
        }
        // The listener thread is the execution slot. The proxy returns only after the claim
        // transaction commits.
        channel.basicAck(tag, false);
        if (execution != null) {
            execute(execution);
        }
    }

    private void execute(TaskExecution execution) {
        long interval = TaskSettings.micros(settings.renewalInterval());
        var renewal =
                renewals.scheduleWithFixedDelay(
                        () -> renew(execution), interval, interval, TimeUnit.MICROSECONDS);
        var timer = Timer.start(meters);
        String outcome = "stale";
        try {
            var handler = handlers.get(execution.type());
            if (handler == null) {
                outcome =
                        recordFailure(
                                execution, "HANDLER_UNAVAILABLE", TaskSettings.Retry.STANDARD);
            } else if (tasks.commit(execution, handler.execute(execution))) {
                outcome = "succeeded";
            }
        } catch (ProcessingTasks.ExpiredTaskCommit e) {
            log.info(
                    "Discarded expired result for taskId={} executionId={}",
                    execution.taskId(),
                    execution.executionId());
        } catch (PermanentTaskFailure e) {
            outcome = recordFailure(execution, e.code(), TaskSettings.Retry.NONE);
        } catch (TransientProviderFailure e) {
            outcome = recordFailure(execution, e.getMessage(), TaskSettings.Retry.PROVIDER);
        } catch (InterruptedException e) {
            // Shutdown leaves the task eligible for recovery after the last successful renewal.
            Thread.currentThread().interrupt();
            outcome = "interrupted";
        } catch (Exception e) {
            log.warn(
                    "Task execution failed taskId={} executionId={} cause={}",
                    execution.taskId(),
                    execution.executionId(),
                    e.getClass().getSimpleName());
            outcome = recordFailure(execution, "EXECUTION_ERROR", TaskSettings.Retry.STANDARD);
        } finally {
            renewal.cancel(false);
            timer.stop(
                    meters.timer(
                            "kiravideo.tasks.execution",
                            "type",
                            execution.type().name(),
                            "outcome",
                            outcome));
        }
    }

    private String recordFailure(TaskExecution execution, String code, TaskSettings.Retry retry) {
        try {
            return tasks.fail(execution, code, retry) ? "failed" : "stale";
        } catch (DataAccessException | TransactionException e) {
            log.warn(
                    "Could not record task failure; leaving taskId={} for lease recovery",
                    execution.taskId());
            return "unrecorded";
        }
    }

    private void renew(TaskExecution execution) {
        try {
            tasks.renew(execution);
        } catch (DataAccessException | TransactionException e) {
            log.warn(
                    "Task lease renewal failed taskId={} executionId={}",
                    execution.taskId(),
                    execution.executionId());
        }
    }
}
