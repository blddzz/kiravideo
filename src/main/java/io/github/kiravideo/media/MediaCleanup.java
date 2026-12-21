package io.github.kiravideo.media;

import io.github.kiravideo.infra.storage.ObjectStorage;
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
        name = "kiravideo.features.media-cleanup",
        havingValue = "true",
        matchIfMissing = true)
class MediaCleanup {

    private static final Logger log = LoggerFactory.getLogger(MediaCleanup.class);
    private final MediaArtifacts artifacts;
    private final ProcessingTasks tasks;
    private final ObjectStorage storage;
    private final MediaSettings settings;

    MediaCleanup(
            MediaArtifacts artifacts,
            ProcessingTasks tasks,
            ObjectStorage storage,
            MediaSettings settings) {
        this.artifacts = artifacts;
        this.tasks = tasks;
        this.storage = storage;
        this.settings = settings;
    }

    @Scheduled(
            fixedDelayString = "${kiravideo.media.cleanup-interval:PT5M}",
            initialDelayString = "PT1M")
    void clean() {
        long retention = Math.max(3_600, settings.segmentSignature().toSeconds() + 60);
        var candidates =
                tasks.inactiveCandidates(
                        () -> artifacts.staleCandidates(retention),
                        MediaArtifacts.StaleArtifact::execution);
        for (var candidate : candidates) {
            try {
                storage.keys(candidate.prefix()).forEach(storage::delete);
                artifacts.discard(candidate.prefix());
            } catch (RuntimeException error) {
                log.warn(
                        "Could not reclaim obsolete HLS objects, error type {}",
                        error.getClass().getSimpleName());
            }
        }
    }
}
