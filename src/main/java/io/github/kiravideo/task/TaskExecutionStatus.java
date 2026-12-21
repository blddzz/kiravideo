package io.github.kiravideo.task;

public enum TaskExecutionStatus {
    PENDING,
    RUNNING,
    WAIT_RETRY,
    SUCCEEDED,
    FAILED,
    CANCELLED;

    public boolean isTerminal() {
        return switch (this) {
            case FAILED, CANCELLED, SUCCEEDED -> true;
            case PENDING, RUNNING, WAIT_RETRY -> false;
        };
    }
}
