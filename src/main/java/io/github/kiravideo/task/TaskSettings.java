package io.github.kiravideo.task;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

@ConfigurationProperties("kiravideo.tasks")
record TaskSettings(
        @DefaultValue("90s") Duration lease,
        @DefaultValue("30s") Duration renewalInterval,
        @DefaultValue("3") int maxAttempts,
        @DefaultValue({"30s", "2m"}) List<Duration> executionRetryDelays,
        @DefaultValue("30s") Duration deliveryLease,
        @DefaultValue("5s") Duration deliveryRetryDelay,
        @DefaultValue("5s") Duration confirmTimeout,
        @DefaultValue("1") int transcodeConcurrency,
        @DefaultValue("2") int aiConcurrency) {

    TaskSettings {
        if (micros(renewalInterval) <= 0 || renewalInterval.compareTo(lease) >= 0) {
            throw new IllegalArgumentException(
                    "Task renewal interval must be positive and shorter than the lease");
        }
        if (micros(confirmTimeout) <= 0
                || confirmTimeout.compareTo(deliveryLease) >= 0
                || deliveryRetryDelay.isNegative()) {
            throw new IllegalArgumentException(
                    "Task confirmation timeout must fit within a delivery lease");
        }
        if (maxAttempts < 1
                || executionRetryDelays.isEmpty()
                || executionRetryDelays.stream().anyMatch(Duration::isNegative)
                || transcodeConcurrency < 1
                || aiConcurrency < 1) {
            throw new IllegalArgumentException(
                    "Task retry and worker concurrency settings are invalid");
        }
        executionRetryDelays = List.copyOf(executionRetryDelays);
    }

    enum Retry {
        STANDARD,
        PROVIDER,
        NONE
    }

    Long retryMicros(int attempt, Retry policy) {
        if (policy == Retry.NONE || attempt >= maxAttempts) {
            return null;
        }
        if (policy == Retry.PROVIDER) {
            long cap = Math.min(30, 1L << Math.min(attempt, 5)) * 1_000_000;
            return ThreadLocalRandom.current().nextLong(cap / 2, cap + 1);
        }
        return micros(
                executionRetryDelays.get(Math.min(attempt - 1, executionRetryDelays.size() - 1)));
    }

    static long micros(Duration duration) {
        return duration.toNanos() / 1_000;
    }
}
