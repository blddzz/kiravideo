package io.github.kiravideo.video.cache;

import io.github.kiravideo.infra.cache.RedisReadCircuit;
import io.github.kiravideo.infra.messaging.QueueTopology;
import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageListener;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Configuration(proxyBeanMethods = false)
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "video-cache", havingValue = "true")
@ConditionalOnProperty(
        prefix = "kiravideo.features",
        name = "task-messaging",
        havingValue = "true",
        matchIfMissing = true)
class CatalogRefreshMessaging {
    private static final String EXCHANGE = "kiravideo.catalog-cache";
    private static final String QUEUE = EXCHANGE + ".refresh";
    private static final String ROUTING_KEY = "refresh";
    private static final Logger log = LoggerFactory.getLogger(CatalogRefreshMessaging.class);

    @Bean
    Declarables catalogRefreshTopology(
            @Value("${kiravideo.messaging.queue-type:classic}") String type) {
        var exchange = new DirectExchange(EXCHANGE, true, false);
        var queue = QueueTopology.work(QUEUE, type);
        var declarations =
                new ArrayList<Declarable>(
                        List.of(
                                exchange,
                                queue,
                                BindingBuilder.bind(queue).to(exchange).with(ROUTING_KEY)));
        declarations.addAll(QueueTopology.deadLetters(type, QUEUE));
        return new Declarables(declarations);
    }

    @Bean
    Dispatcher catalogRefreshDispatcher(
            CatalogRefreshStore store,
            RabbitTemplate rabbit,
            MeterRegistry meters,
            StringRedisTemplate redis,
            RedisReadCircuit circuit) {
        return new Dispatcher(store, rabbit, meters, redis, circuit);
    }

    @Bean
    SimpleMessageListenerContainer catalogRefreshListener(
            ConnectionFactory connections,
            CatalogRefreshStore store,
            PublicVideoCache details,
            CachedCatalogResponses catalog,
            MeterRegistry meters) {
        var listener = new SimpleMessageListenerContainer(connections);
        listener.setQueueNames(QUEUE);
        listener.setConcurrentConsumers(1);
        listener.setPrefetchCount(1);
        listener.setDefaultRequeueRejected(false);
        listener.setMissingQueuesFatal(false);
        listener.setMessageListener(
                (MessageListener)
                        message -> {
                            long videoId;
                            long revision;
                            try {
                                if (message.getBody().length > 64) {
                                    throw new IllegalArgumentException();
                                }
                                var parts =
                                        new String(message.getBody(), StandardCharsets.UTF_8)
                                                .split(":", -1);
                                if (parts.length != 2) {
                                    throw new IllegalArgumentException();
                                }
                                videoId = Long.parseLong(parts[0]);
                                revision = Long.parseLong(parts[1]);
                                if (videoId < 1 || revision < 1) {
                                    throw new IllegalArgumentException();
                                }
                            } catch (IllegalArgumentException invalid) {
                                meters.counter(
                                                "kiravideo.video.catalog.refresh",
                                                "outcome",
                                                "invalid")
                                        .increment();
                                return;
                            }
                            try {
                                if (!store.needsApply(videoId, revision)) {
                                    meters.counter(
                                                    "kiravideo.video.catalog.refresh",
                                                    "outcome",
                                                    "duplicate")
                                            .increment();
                                    return;
                                }
                                details.evict(videoId);
                                catalog.prewarm();
                                // This durable marker precedes the queue ACK. Re-delivery cannot
                                // roll it backwards.
                                store.applied(videoId, revision);
                                meters.counter(
                                                "kiravideo.video.catalog.refresh",
                                                "outcome",
                                                "applied")
                                        .increment();
                            } catch (RuntimeException unavailable) {
                                meters.counter(
                                                "kiravideo.video.catalog.refresh",
                                                "outcome",
                                                "retry")
                                        .increment();
                                log.warn(
                                        "Catalog cache refresh deferred videoId={} revision={} cause={}",
                                        videoId,
                                        revision,
                                        unavailable.getClass().getSimpleName());
                                // The MySQL intent stays pending; do not hot-loop the same failed
                                // broker message.
                                throw new AmqpRejectAndDontRequeueException(
                                        "Refresh will retry through its durable Outbox",
                                        unavailable);
                            }
                        });
        return listener;
    }

    static final class Dispatcher implements DisposableBean {
        private final CatalogRefreshStore store;
        private final RabbitTemplate rabbit;
        private final MeterRegistry meters;
        private final StringRedisTemplate redis;
        private final RedisReadCircuit circuit;
        private final AtomicBoolean running = new AtomicBoolean();
        private final ExecutorService executor =
                Executors.newSingleThreadExecutor(
                        Thread.ofPlatform().daemon().name("catalog-outbox-", 0).factory());

        Dispatcher(
                CatalogRefreshStore store,
                RabbitTemplate rabbit,
                MeterRegistry meters,
                StringRedisTemplate redis,
                RedisReadCircuit circuit) {
            this.store = store;
            this.rabbit = rabbit;
            this.meters = meters;
            this.redis = redis;
            this.circuit = circuit;
        }

        @Scheduled(fixedDelay = 500)
        public void dispatch() {
            if (running.compareAndSet(false, true)) {
                try {
                    executor.execute(
                            () -> {
                                try {
                                    // Keep intents in MySQL during a shared Redis outage instead of
                                    // growing the broker backlog.
                                    circuit.call(
                                            () ->
                                                    redis.hasKey(
                                                            "kiravideo:catalog:availability-probe"));
                                    for (int i = 0;
                                            i < 16 && !Thread.currentThread().isInterrupted();
                                            i++) {
                                        var claim = store.claim();
                                        if (claim == null) {
                                            return;
                                        }
                                        boolean confirmed = publish(claim);
                                        boolean recorded = store.finishSend(claim, confirmed);
                                        meters.counter(
                                                        "kiravideo.video.catalog.delivery",
                                                        "outcome",
                                                        !recorded
                                                                ? "stale"
                                                                : confirmed
                                                                        ? "confirmed"
                                                                        : "failed")
                                                .increment();
                                    }
                                } catch (RuntimeException unavailable) {
                                    log.warn(
                                            "Catalog cache delivery deferred cause={}",
                                            unavailable.getClass().getSimpleName());
                                } finally {
                                    running.set(false);
                                }
                            });
                } catch (RuntimeException stopped) {
                    running.set(false);
                    if (!executor.isShutdown()) {
                        throw stopped;
                    }
                }
            }
        }

        private boolean publish(CatalogRefreshStore.Claim claim) {
            var correlation = new CorrelationData(claim.token());
            var message =
                    MessageBuilder.withBody(
                                    (claim.videoId() + ":" + claim.revision())
                                            .getBytes(StandardCharsets.UTF_8))
                            .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                            .setMessageId("catalog:" + claim.videoId() + ":" + claim.revision())
                            .build();
            try {
                rabbit.send(EXCHANGE, ROUTING_KEY, message, correlation);
                return correlation.getFuture().get(5, TimeUnit.SECONDS).ack()
                        && correlation.getReturned() == null;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception unavailable) {
                log.debug(
                        "Catalog cache publish unconfirmed cause={}",
                        unavailable.getClass().getSimpleName());
            }
            return false;
        }

        @Override
        public void destroy() {
            executor.shutdownNow();
        }
    }
}
