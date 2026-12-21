package io.github.kiravideo.task;

import io.github.kiravideo.infra.messaging.QueueTopology;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.AnonymousQueue;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.MessageListener;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
        prefix = "kiravideo.features",
        name = "task-messaging",
        havingValue = "true",
        matchIfMissing = true)
class TaskMessagingConfiguration {

    static final String TASK_EXCHANGE = "kiravideo.tasks";
    static final String TRANSCODE = "transcode";
    static final String AI = "ai";
    static final String TRANSCODE_QUEUE = TASK_EXCHANGE + "." + TRANSCODE;
    static final String AI_QUEUE = TASK_EXCHANGE + "." + AI;
    static final String STATUS_EXCHANGE = "kiravideo.video-status";

    @Bean
    Declarables taskTopology(@Value("${kiravideo.messaging.queue-type:classic}") String type) {
        var exchange = new DirectExchange(TASK_EXCHANGE);
        var transcode = QueueTopology.work(TRANSCODE_QUEUE, type);
        var ai = QueueTopology.work(AI_QUEUE, type);
        var declarations =
                new ArrayList<Declarable>(
                        List.of(
                                exchange,
                                transcode,
                                ai,
                                new FanoutExchange(STATUS_EXCHANGE),
                                BindingBuilder.bind(transcode).to(exchange).with(TRANSCODE),
                                BindingBuilder.bind(ai).to(exchange).with(AI)));
        declarations.addAll(QueueTopology.deadLetters(type, TRANSCODE_QUEUE, AI_QUEUE));
        return new Declarables(declarations);
    }

    @Bean
    @Profile("!worker")
    Queue taskStatusQueue() {
        return new AnonymousQueue(java.util.Map.of("x-queue-type", "classic"));
    }

    @Bean
    @Profile("!worker")
    Declarables taskStatusBinding(Queue taskStatusQueue) {
        return new Declarables(
                BindingBuilder.bind(taskStatusQueue).to(new FanoutExchange(STATUS_EXCHANGE)));
    }

    @Bean
    @Profile("!worker")
    SimpleMessageListenerContainer taskStatusListener(
            ConnectionFactory connectionFactory,
            Queue taskStatusQueue,
            ApplicationEventPublisher events) {
        var listener = new SimpleMessageListenerContainer(connectionFactory);
        listener.setQueues(taskStatusQueue);
        listener.setDefaultRequeueRejected(false);
        listener.setMissingQueuesFatal(false);
        listener.setMessageListener(
                (MessageListener)
                        message -> {
                            long videoId;
                            try {
                                videoId =
                                        Long.parseLong(
                                                new String(
                                                        message.getBody(), StandardCharsets.UTF_8));
                            } catch (NumberFormatException e) {
                                return;
                            }
                            if (videoId > 0) {
                                events.publishEvent(new VideoStatusChanged(videoId));
                            }
                        });
        return listener;
    }

    @Bean
    TaskStatusPublisher taskStatusPublisher(RabbitTemplate rabbit) {
        return new TaskStatusPublisher(rabbit);
    }

    @Bean
    @Profile("worker")
    TaskOutboxDispatcher taskOutboxDispatcher(
            ProcessingTasks tasks,
            TaskSettings settings,
            RabbitTemplate rabbit,
            MeterRegistry meters) {
        return new TaskOutboxDispatcher(tasks, settings, rabbit, meters);
    }

    @Bean(destroyMethod = "shutdownNow")
    @Profile("worker")
    ScheduledExecutorService taskLeaseRenewals(TaskSettings settings) {
        return Executors.newScheduledThreadPool(
                settings.transcodeConcurrency() + settings.aiConcurrency(),
                Thread.ofPlatform().daemon().name("task-renewal-", 0).factory());
    }

    @Bean
    @Profile("worker")
    TaskWorker taskWorker(
            ProcessingTasks tasks,
            TaskSettings settings,
            ScheduledExecutorService taskLeaseRenewals,
            MeterRegistry meters,
            List<TaskHandler> handlers) {
        return new TaskWorker(tasks, settings, taskLeaseRenewals, meters, handlers);
    }

    @Bean
    @Profile("worker")
    SimpleMessageListenerContainer transcodeTaskListener(
            ConnectionFactory connectionFactory, TaskWorker worker, TaskSettings settings) {
        return workerListener(
                connectionFactory, worker, TRANSCODE_QUEUE, settings.transcodeConcurrency());
    }

    @Bean
    @Profile("worker")
    SimpleMessageListenerContainer aiTaskListener(
            ConnectionFactory connectionFactory, TaskWorker worker, TaskSettings settings) {
        return workerListener(connectionFactory, worker, AI_QUEUE, settings.aiConcurrency());
    }

    private SimpleMessageListenerContainer workerListener(
            ConnectionFactory connectionFactory,
            TaskWorker worker,
            String queueName,
            int concurrency) {
        var listener = new SimpleMessageListenerContainer(connectionFactory);
        listener.setQueueNames(queueName);
        listener.setConcurrentConsumers(concurrency);
        listener.setPrefetchCount(1);
        listener.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        listener.setMissingQueuesFatal(false);
        listener.setMessageListener((ChannelAwareMessageListener) worker::consume);
        return listener;
    }
}
