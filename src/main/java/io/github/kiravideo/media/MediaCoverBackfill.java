package io.github.kiravideo.media;

import io.github.kiravideo.infra.storage.ObjectStorage;
import io.github.kiravideo.video.VideoArtifactReferences;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;

@Component
@Profile("worker")
class MediaCoverBackfill {

    private static final Logger log = LoggerFactory.getLogger(MediaCoverBackfill.class);

    private final VideoArtifactReferences references;
    private final ObjectStorage storage;
    private final MediaTools tools;
    private long afterId;

    MediaCoverBackfill(
            VideoArtifactReferences references, ObjectStorage storage, MediaTools tools) {
        this.references = references;
        this.storage = storage;
        this.tools = tools;
    }

    @Scheduled(
            fixedDelayString = "${kiravideo.media.cover-backfill-interval:PT30S}",
            initialDelayString = "PT5S")
    void backfill() {
        var missing = references.missingCovers(afterId);
        if (missing.isEmpty()) {
            afterId = 0;
            return;
        }
        for (var video : missing) {
            afterId = video.id();
            try {
                generate(video.prefix());
                references.markCovered(video);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException | RuntimeException error) {
                log.warn(
                        "Could not backfill cover for video {}, error type {}",
                        video.id(),
                        error.getClass().getSimpleName());
            }
        }
    }

    private void generate(String prefix) throws IOException, InterruptedException {
        String key = prefix + "cover.jpg";
        if (storage.stat(key).filter(info -> info.size() > 0).isPresent()) {
            return;
        }
        var scratch = Files.createTempDirectory("kiravideo-cover-");
        var segment = scratch.resolve("segment.ts");
        var cover = scratch.resolve("cover.jpg");
        try {
            try (var input = storage.open(prefix + "low-00000.ts")) {
                Files.copy(input, segment);
            }
            tools.cover(segment, cover);
            storage.put(key, "image/jpeg", cover);
        } finally {
            try {
                Files.deleteIfExists(cover);
                Files.deleteIfExists(segment);
                Files.deleteIfExists(scratch);
            } catch (IOException error) {
                log.warn(
                        "Could not remove cover scratch files, error type {}",
                        error.getClass().getSimpleName());
            }
        }
    }
}
