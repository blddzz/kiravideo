package io.github.kiravideo.infra.messaging;

import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;

import java.util.ArrayList;
import java.util.List;

/** Classic is unchanged for existing deployments. Quorum is opt-in for the isolated HA broker. */
public final class QueueTopology {
    private static final String DEAD = "kiravideo.dead-letters";

    private QueueTopology() {}

    public static Queue work(String name, String type) {
        if ("classic".equals(type)) {
            return new Queue(name, true);
        }
        if (!"quorum".equals(type)) {
            throw new IllegalArgumentException("Queue type must be classic or quorum");
        }
        return QueueBuilder.durable(name)
                .quorum()
                .withArgument("x-max-length", 10000)
                .withArgument("x-overflow", "reject-publish")
                .withArgument("x-delivery-limit", 5)
                .withArgument("x-dead-letter-exchange", DEAD)
                .withArgument("x-dead-letter-routing-key", name)
                .build();
    }

    public static List<Declarable> deadLetters(String type, String... names) {
        var result = new ArrayList<Declarable>();
        if (!"quorum".equals(type)) {
            return result;
        }
        var exchange = new DirectExchange(DEAD, true, false);
        result.add(exchange);
        for (String name : names) {
            var queue =
                    QueueBuilder.durable(name + ".dead")
                            .quorum()
                            .withArgument("x-max-length", 10000)
                            .withArgument("x-message-ttl", 86400000)
                            .build();
            result.add(queue);
            result.add(BindingBuilder.bind(queue).to(exchange).with(name));
        }
        return result;
    }
}
