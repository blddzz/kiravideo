package io.github.kiravideo.media;

import io.github.kiravideo.infra.storage.ObjectStorage;
import io.github.kiravideo.task.PermanentTaskFailure;
import io.github.kiravideo.task.ProcessingTasks;
import io.github.kiravideo.task.TaskExecution;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;

@Component
@Profile("worker")
class HlsOutputUpload {

    private final ObjectStorage storage;
    private final ProcessingTasks tasks;
    private final MediaSettings settings;

    HlsOutputUpload(ObjectStorage storage, ProcessingTasks tasks, MediaSettings settings) {
        this.storage = storage;
        this.tasks = tasks;
        this.settings = settings;
    }

    void write(TaskExecution execution, String prefix, List<Path> outputs) throws Exception {
        var remaining = outputs.iterator();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var completed = new ExecutorCompletionService<Void>(executor);
            int inFlight = 0;
            try {
                while (remaining.hasNext() || inFlight > 0) {
                    while (remaining.hasNext() && inFlight < settings.outputUploadConcurrency()) {
                        Path file = remaining.next();
                        completed.submit(
                                () -> {
                                    writeOne(execution, prefix, file);
                                    return null;
                                });
                        inFlight++;
                    }
                    completed.take().get();
                    inFlight--;
                }
            } catch (ExecutionException error) {
                if (error.getCause() instanceof Exception cause) {
                    throw cause;
                }
                if (error.getCause() instanceof Error cause) {
                    throw cause;
                }
                throw error;
            } finally {
                // Stop outstanding writes on failure. Closing the executor waits before scratch
                // cleanup.
                executor.shutdownNow();
            }
        }
    }

    private void writeOne(TaskExecution execution, String prefix, Path file)
            throws PermanentTaskFailure {
        if (!tasks.isExecutionActive(execution)) {
            throw new PermanentTaskFailure("STALE_EXECUTION");
        }
        String name = file.getFileName().toString();
        String contentType =
                name.endsWith(".ts")
                        ? "video/mp2t"
                        : name.equals("cover.jpg") ? "image/jpeg" : "application/vnd.apple.mpegurl";
        storage.put(prefix + name, contentType, file);
    }
}
