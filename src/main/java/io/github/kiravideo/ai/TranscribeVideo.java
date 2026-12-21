package io.github.kiravideo.ai;

import io.github.kiravideo.infra.storage.ObjectStorage;
import io.github.kiravideo.media.MediaTools;
import io.github.kiravideo.task.PermanentTaskFailure;
import io.github.kiravideo.task.ProcessingTasks;
import io.github.kiravideo.task.TaskExecution;
import io.github.kiravideo.task.TaskHandler;
import io.github.kiravideo.task.TaskResult;
import io.github.kiravideo.task.TaskType;
import io.github.kiravideo.video.VideoArtifactReferences;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

@Component
@Profile("worker")
class TranscribeVideo implements TaskHandler {

    private static final Logger log = LoggerFactory.getLogger(TranscribeVideo.class);

    private final SubtitleRepository subtitles;
    private final VideoArtifactReferences references;
    private final ProcessingTasks tasks;
    private final ObjectStorage objects;
    private final MediaTools media;
    private final SiliconFlowTranscription transcription;

    TranscribeVideo(
            SubtitleRepository subtitles,
            VideoArtifactReferences references,
            ProcessingTasks tasks,
            ObjectStorage objects,
            MediaTools media,
            SiliconFlowTranscription transcription) {
        this.subtitles = subtitles;
        this.references = references;
        this.tasks = tasks;
        this.objects = objects;
        this.media = media;
        this.transcription = transcription;
    }

    @Override
    public TaskType type() {
        return TaskType.TRANSCRIBE;
    }

    @Override
    public TaskResult execute(TaskExecution execution) throws Exception {
        String sourceKey =
                references.sourceKey(execution.videoId(), execution.inputVersion()).orElse(null);
        if (sourceKey == null) {
            throw new PermanentTaskFailure("SOURCE_UNAVAILABLE");
        }
        Path scratch = Files.createTempDirectory("kiravideo-asr-");
        Path source = scratch.resolve("source.mp4");
        Path audio = scratch.resolve("audio.mp3");
        try {
            try (var input = objects.open(sourceKey)) {
                Files.copy(input, source);
            }
            List<SubtitleRepository.RawSegment> transcript =
                    media.extractAudio(source, audio) ? transcription.transcribe(audio) : List.of();
            if (transcript.isEmpty()) {
                return TaskResult.withReference(
                        "NO_SPEECH", () -> subtitles.markNoSpeech(execution.videoId()));
            }
            return () -> {
                long trackId = subtitles.saveTranscription(execution, transcript);
                tasks.registerSubtitleFollowups(execution.videoId(), trackId);
            };
        } finally {
            for (Path path : List.of(audio, source, scratch)) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException failure) {
                    log.warn(
                            "Could not remove transcription scratch data, cause={}",
                            failure.getClass().getSimpleName());
                }
            }
        }
    }
}
