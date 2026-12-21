package io.github.kiravideo.task;

public interface TaskHandler {

    TaskType type();

    // Perform external work here using an output path unique to the task and execution.
    TaskResult execute(TaskExecution execution) throws Exception;
}
