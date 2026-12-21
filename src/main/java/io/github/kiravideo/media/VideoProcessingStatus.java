package io.github.kiravideo.media;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.github.kiravideo.task.ProcessingTasks;
import io.github.kiravideo.task.TaskExecutionStatus;
import io.github.kiravideo.task.TaskStatus;
import io.github.kiravideo.task.TaskType;
import io.github.kiravideo.video.VideoAiReadiness;
import io.github.kiravideo.video.VideoRow;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Component
@Profile("!worker")
final class VideoProcessingStatus {
    private final ProcessingTasks tasks;
    private final VideoAiReadiness readiness;

    VideoProcessingStatus(ProcessingTasks tasks, VideoAiReadiness readiness) {
        this.tasks = tasks;
        this.readiness = readiness;
    }

    Status snapshot(long videoId, VideoRow video) {
        var ai = readiness.forTrack(video.currentSubtitleTrackId());
        var processing =
                processing(
                        video,
                        readiness,
                        ai,
                        tasks.currentStates(
                                videoId, video.sourceUploadId(), video.currentSubtitleTrackId()));
        return new Status(
                video.hlsPrefix() != null,
                video.subtitleState(),
                ai.aiReady(),
                ai.questionsReady(),
                processing,
                video.updatedAt(),
                null);
    }

    List<TaskStatus> ownerTasks(long videoId) {
        return tasks.statusForVideo(videoId);
    }

    /** Public product states only; task IDs/errors and owner diagnostics never enter this representation. */
    static Processing processing(
            VideoRow video,
            VideoAiReadiness ai,
            VideoAiReadiness.Status ready,
            Map<TaskType, TaskExecutionStatus> stages) {
        String hls =
                video.hlsPrefix() != null
                        ? "READY"
                        : video.sourceUploadId() == null
                                ? "UNAVAILABLE"
                                : stage(stages.get(TaskType.TRANSCODE));
        String subtitles =
                "READY".equals(video.subtitleState())
                        ? "READY"
                        : "NO_SPEECH".equals(video.subtitleState())
                                        || video.sourceUploadId() == null
                                ? "UNAVAILABLE"
                                : stage(stages.get(TaskType.TRANSCRIBE));
        String summary =
                ready.aiReady()
                        ? "READY"
                        : !ai.summaryAvailable()
                                ? "UNAVAILABLE"
                                : dependent(subtitles, stages.get(TaskType.SUMMARIZE));
        String questions =
                ready.questionsReady()
                        ? "READY"
                        : !ai.questionsAvailable()
                                ? "UNAVAILABLE"
                                : dependent(subtitles, stages.get(TaskType.INDEX_SUBTITLES));
        return new Processing(hls, subtitles, summary, questions);
    }

    private static String dependent(String subtitles, TaskExecutionStatus execution) {
        return "UNAVAILABLE".equals(subtitles) || "FAILED".equals(subtitles)
                ? subtitles
                : "PENDING".equals(subtitles) ? "PENDING" : stage(execution);
    }

    private static String stage(TaskExecutionStatus execution) {
        return execution != null && execution.isTerminal() ? "FAILED" : "PENDING";
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Status(
            boolean hlsReady,
            String subtitleState,
            boolean aiReady,
            boolean questionsReady,
            Processing processing,
            LocalDateTime videoVersion,
            List<TaskStatus> tasks) {
        Status withOwnerTasks(List<TaskStatus> ownerTasks) {
            return new Status(
                    hlsReady,
                    subtitleState,
                    aiReady,
                    questionsReady,
                    processing,
                    videoVersion,
                    ownerTasks);
        }
    }

    record Processing(String hls, String subtitles, String summary, String questions) {}
}
