package io.github.kiravideo.ai;

import io.github.kiravideo.task.PermanentTaskFailure;
import io.github.kiravideo.task.ProcessingTasks;
import io.github.kiravideo.task.TaskExecution;
import io.github.kiravideo.task.TaskHandler;
import io.github.kiravideo.task.TaskResult;
import io.github.kiravideo.task.TaskType;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("worker")
class IndexVideoSubtitles implements TaskHandler {

    private static final int BATCH_SIZE = 16;

    private final AiRepository repository;
    private final ProcessingTasks tasks;
    private final SubtitleRepository subtitles;
    private final SubtitleModels models;
    private final QdrantSubtitleIndex index;

    IndexVideoSubtitles(
            AiRepository repository,
            ProcessingTasks tasks,
            SubtitleRepository subtitles,
            SubtitleModels models,
            QdrantSubtitleIndex index) {
        this.repository = repository;
        this.tasks = tasks;
        this.subtitles = subtitles;
        this.models = models;
        this.index = index;
    }

    @Override
    public TaskType type() {
        return TaskType.INDEX_SUBTITLES;
    }

    @Override
    public TaskResult execute(TaskExecution execution) throws PermanentTaskFailure {
        if (!models.embeddingAvailable()) {
            throw new PermanentTaskFailure("EMBEDDING_NOT_CONFIGURED");
        }
        var blocks = SubtitleBlocks.merge(subtitles.segments(execution.inputVersion()));
        if (blocks.isEmpty()) {
            throw new PermanentTaskFailure("SUBTITLE_TRACK_UNAVAILABLE");
        }
        String version = execution.taskId() + "-" + execution.executionId();
        repository.trackIndex(execution, version);
        int dimension = 0;
        for (int start = 0; start < blocks.size(); start += BATCH_SIZE) {
            var batch = blocks.subList(start, Math.min(start + BATCH_SIZE, blocks.size()));
            if (!tasks.isExecutionActive(execution)) {
                throw new PermanentTaskFailure("STALE_EXECUTION");
            }
            var vectors = models.embed(batch.stream().map(SubtitleBlocks.Block::text).toList());
            if (dimension == 0) {
                dimension = vectors.getFirst().length;
                index.prepare(dimension);
            }
            for (float[] vector : vectors) {
                if (vector.length != dimension) {
                    throw new IllegalStateException("Embedding dimension changed during indexing");
                }
            }
            if (!tasks.isExecutionActive(execution)) {
                throw new PermanentTaskFailure("STALE_EXECUTION");
            }
            index.upsert(execution.videoId(), version, batch, vectors);
        }
        return TaskResult.withReference(
                version, () -> subtitles.activateIndex(execution.inputVersion(), version));
    }
}
