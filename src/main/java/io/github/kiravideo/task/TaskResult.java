package io.github.kiravideo.task;

@FunctionalInterface
public interface TaskResult {

    // Commit database changes only. The task engine holds the current video and task row locks.
    void commit();

    default String reference() {
        return null;
    }

    static TaskResult withReference(String reference, Runnable commit) {
        return new TaskResult() {
            @Override
            public void commit() {
                commit.run();
            }

            @Override
            public String reference() {
                return reference;
            }
        };
    }
}
