package io.github.kiravideo.task;

public record TaskStatus(
        long id, TaskType type, TaskExecutionStatus status, String error, int attempt) {}
