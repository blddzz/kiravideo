package io.github.kiravideo.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.kiravideo.task.ProcessingTasks;
import io.github.kiravideo.task.TaskExecutionStatus;
import io.github.kiravideo.task.TaskType;
import io.github.kiravideo.video.VideoAiReadiness;
import io.github.kiravideo.video.VideoRow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Map;

class VideoProcessingStatusTest {

    @ParameterizedTest
    @EnumSource(
            value = TaskExecutionStatus.class,
            names = {"FAILED", "CANCELLED", "SUCCEEDED"})
    void terminalTaskWithoutArtifactMapsEveryStageToFailed(TaskExecutionStatus terminal) {
        var video = videoWithSource(10L, null, "PENDING", null);
        var ai = availableAi();
        var missing = VideoAiReadiness.Status.NOT_READY;

        var hlsAndSubtitles =
                VideoProcessingStatus.processing(
                        video,
                        ai,
                        missing,
                        Map.of(TaskType.TRANSCODE, terminal, TaskType.TRANSCRIBE, terminal));
        assertThat(hlsAndSubtitles.hls()).isEqualTo("FAILED");
        assertThat(hlsAndSubtitles.subtitles()).isEqualTo("FAILED");
        assertThat(hlsAndSubtitles.summary()).isEqualTo("FAILED");
        assertThat(hlsAndSubtitles.questions()).isEqualTo("FAILED");

        var readySubtitles = videoWithSource(10L, "hls/1/1/1/", "READY", 20L);
        var followups =
                VideoProcessingStatus.processing(
                        readySubtitles,
                        ai,
                        missing,
                        Map.of(TaskType.SUMMARIZE, terminal, TaskType.INDEX_SUBTITLES, terminal));
        assertThat(followups.hls()).isEqualTo("READY");
        assertThat(followups.subtitles()).isEqualTo("READY");
        assertThat(followups.summary()).isEqualTo("FAILED");
        assertThat(followups.questions()).isEqualTo("FAILED");
    }

    @ParameterizedTest
    @EnumSource(
            value = TaskExecutionStatus.class,
            names = {"PENDING", "RUNNING", "WAIT_RETRY"})
    void nonTerminalTaskWithoutArtifactMapsEveryStageToPending(TaskExecutionStatus active) {
        var video = videoWithSource(10L, null, "PENDING", null);
        var ai = availableAi();
        var missing = VideoAiReadiness.Status.NOT_READY;

        var hlsAndSubtitles =
                VideoProcessingStatus.processing(
                        video,
                        ai,
                        missing,
                        Map.of(TaskType.TRANSCODE, active, TaskType.TRANSCRIBE, active));
        assertThat(hlsAndSubtitles.hls()).isEqualTo("PENDING");
        assertThat(hlsAndSubtitles.subtitles()).isEqualTo("PENDING");
        assertThat(hlsAndSubtitles.summary()).isEqualTo("PENDING");
        assertThat(hlsAndSubtitles.questions()).isEqualTo("PENDING");

        var readySubtitles = videoWithSource(10L, "hls/1/1/1/", "READY", 20L);
        var followups =
                VideoProcessingStatus.processing(
                        readySubtitles,
                        ai,
                        missing,
                        Map.of(TaskType.SUMMARIZE, active, TaskType.INDEX_SUBTITLES, active));
        assertThat(followups.summary()).isEqualTo("PENDING");
        assertThat(followups.questions()).isEqualTo("PENDING");
    }

    @Test
    void absentTaskStateMapsToPendingAndNoSpeechMapsToUnavailable() {
        var ai = availableAi();
        var missing = VideoAiReadiness.Status.NOT_READY;

        var waiting = videoWithSource(10L, null, "PENDING", null);
        var absent = VideoProcessingStatus.processing(waiting, ai, missing, Map.of());
        assertThat(absent.hls()).isEqualTo("PENDING");
        assertThat(absent.subtitles()).isEqualTo("PENDING");
        assertThat(absent.summary()).isEqualTo("PENDING");
        assertThat(absent.questions()).isEqualTo("PENDING");

        var noSpeech = videoWithSource(10L, "hls/1/1/1/", "NO_SPEECH", null);
        var unavailable =
                VideoProcessingStatus.processing(
                        noSpeech,
                        ai,
                        missing,
                        Map.of(TaskType.TRANSCRIBE, TaskExecutionStatus.SUCCEEDED));
        assertThat(unavailable.hls()).isEqualTo("READY");
        assertThat(unavailable.subtitles()).isEqualTo("UNAVAILABLE");
        assertThat(unavailable.summary()).isEqualTo("UNAVAILABLE");
        assertThat(unavailable.questions()).isEqualTo("UNAVAILABLE");
    }

    @Test
    void snapshotUsesTypedCurrentStatesFromProcessingTasks() {
        var tasks = mock(ProcessingTasks.class);
        var readiness = availableAi();
        var video = videoWithSource(10L, "hls/7/1/1/", "READY", 20L);
        when(readiness.forTrack(20L)).thenReturn(VideoAiReadiness.Status.NOT_READY);
        when(tasks.currentStates(7L, 10L, 20L))
                .thenReturn(
                        Map.of(
                                TaskType.SUMMARIZE,
                                TaskExecutionStatus.CANCELLED,
                                TaskType.INDEX_SUBTITLES,
                                TaskExecutionStatus.RUNNING));

        var snapshot = new VideoProcessingStatus(tasks, readiness).snapshot(7L, video);

        assertThat(snapshot.processing().hls()).isEqualTo("READY");
        assertThat(snapshot.processing().subtitles()).isEqualTo("READY");
        assertThat(snapshot.processing().summary()).isEqualTo("FAILED");
        assertThat(snapshot.processing().questions()).isEqualTo("PENDING");
    }

    private static VideoRow videoWithSource(
            Long sourceUploadId, String hlsPrefix, String subtitleState, Long trackId) {
        var video = mock(VideoRow.class);
        when(video.sourceUploadId()).thenReturn(sourceUploadId);
        when(video.hlsPrefix()).thenReturn(hlsPrefix);
        when(video.subtitleState()).thenReturn(subtitleState);
        when(video.currentSubtitleTrackId()).thenReturn(trackId);
        return video;
    }

    private static VideoAiReadiness availableAi() {
        var ai = mock(VideoAiReadiness.class);
        when(ai.summaryAvailable()).thenReturn(true);
        when(ai.questionsAvailable()).thenReturn(true);
        return ai;
    }
}
