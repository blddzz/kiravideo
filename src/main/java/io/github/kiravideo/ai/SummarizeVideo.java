package io.github.kiravideo.ai;

import io.github.kiravideo.task.PermanentTaskFailure;
import io.github.kiravideo.task.TaskExecution;
import io.github.kiravideo.task.TaskHandler;
import io.github.kiravideo.task.TaskResult;
import io.github.kiravideo.task.TaskType;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("worker")
class SummarizeVideo implements TaskHandler {

    private final SubtitleRepository repository;
    private final SubtitleModels models;

    SummarizeVideo(SubtitleRepository repository, SubtitleModels models) {
        this.repository = repository;
        this.models = models;
    }

    @Override
    public TaskType type() {
        return TaskType.SUMMARIZE;
    }

    @Override
    public TaskResult execute(TaskExecution execution) throws PermanentTaskFailure {
        if (!models.chatAvailable()) {
            throw new PermanentTaskFailure("CHAT_NOT_CONFIGURED");
        }
        var subtitles = repository.segments(execution.inputVersion());
        if (subtitles.isEmpty()) {
            throw new PermanentTaskFailure("SUBTITLE_TRACK_UNAVAILABLE");
        }
        var summary = models.summarize(subtitles);
        return () -> repository.saveSummary(execution.inputVersion(), summary);
    }
}
