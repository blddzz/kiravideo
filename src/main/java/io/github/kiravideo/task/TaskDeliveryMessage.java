package io.github.kiravideo.task;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

record TaskDeliveryMessage(long taskId, int deliveryRound) {

    TaskDeliveryMessage {
        if (taskId <= 0 || deliveryRound <= 0) {
            throw new IllegalArgumentException(
                    "Task delivery identifiers must be positive: " + taskId + ":" + deliveryRound);
        }
    }

    static byte[] encode(long taskId, int deliveryRound) {
        return new TaskDeliveryMessage(taskId, deliveryRound).encode();
    }

    byte[] encode() {
        return (taskId + ":" + deliveryRound).getBytes(StandardCharsets.UTF_8);
    }

    static Optional<TaskDeliveryMessage> decode(byte[] body) {
        if (body == null || body.length == 0) {
            return Optional.empty();
        }
        String[] parts = new String(body, StandardCharsets.UTF_8).split(":", -1);
        if (parts.length != 2) {
            return Optional.empty();
        }
        try {
            long taskId = Long.parseLong(parts[0]);
            int deliveryRound = Integer.parseInt(parts[1]);
            if (taskId <= 0 || deliveryRound <= 0) {
                return Optional.empty();
            }
            return Optional.of(new TaskDeliveryMessage(taskId, deliveryRound));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }
}
