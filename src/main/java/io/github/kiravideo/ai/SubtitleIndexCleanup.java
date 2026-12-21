package io.github.kiravideo.ai;

import io.github.kiravideo.task.ProcessingTasks;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("worker")
@ConditionalOnProperty(
        name = "kiravideo.features.ai-cleanup",
        havingValue = "true",
        matchIfMissing = true)
class SubtitleIndexCleanup {

    private static final Logger log = LoggerFactory.getLogger(SubtitleIndexCleanup.class);

    private final AiRepository repository;
    private final ProcessingTasks tasks;
    private final QdrantSubtitleIndex index;

    SubtitleIndexCleanup(
            AiRepository repository, ProcessingTasks tasks, QdrantSubtitleIndex index) {
        this.repository = repository;
        this.tasks = tasks;
        this.index = index;
    }

    @Scheduled(
            fixedDelayString = "${kiravideo.ai.cleanup-interval:PT5M}",
            initialDelayString = "PT1M")
    void clean() {
        var candidates =
                tasks.inactiveCandidates(
                        repository::staleIndexes, AiRepository.IndexAttempt::execution);
        for (var attempt : candidates) {
            try {
                index.delete(attempt.videoId(), attempt.version());
                repository.forgetIndex(attempt.version());
            } catch (RuntimeException failure) {
                log.warn(
                        "Could not remove stale subtitle index, cause={}",
                        failure.getClass().getSimpleName());
            }
        }
    }
}
