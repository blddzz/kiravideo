package io.github.kiravideo.task;

public record TaskExecution(
        long taskId,
        long videoId,
        TaskType type,
        long inputVersion,
        int deliveryRound,
        long executionId,
        int attempt) {}
