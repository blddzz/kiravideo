package io.github.kiravideo.task;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.transaction.event.TransactionalEventListener;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

class TaskStatusPublisher implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(TaskStatusPublisher.class);

    private final RabbitTemplate rabbit;
    private final ThreadPoolExecutor notifications =
            new ThreadPoolExecutor(
                    1,
                    1,
                    0,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(128),
                    Thread.ofPlatform().daemon().name("task-status-", 0).factory(),
                    new ThreadPoolExecutor.DiscardPolicy());

    TaskStatusPublisher(RabbitTemplate rabbit) {
        this.rabbit = rabbit;
    }

    @TransactionalEventListener
    public void sendAfterCommit(ProcessingTasks.TaskStatusCommitted event) {
        // These messages hint that readers should re-query MySQL. SSE periodic refresh covers
        // missed hints.
        notifications.execute(
                () -> {
                    try {
                        rabbit.send(
                                TaskMessagingConfiguration.STATUS_EXCHANGE,
                                "",
                                new Message(
                                        Long.toString(event.videoId())
                                                .getBytes(StandardCharsets.UTF_8)));
                    } catch (RuntimeException e) {
                        log.debug("Could not publish status hint for videoId={}", event.videoId());
                    }
                });
    }

    @Override
    public void destroy() {
        notifications.shutdownNow();
    }
}
