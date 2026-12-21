package io.github.kiravideo.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

import io.github.kiravideo.account.SessionViewers;
import io.github.kiravideo.infra.database.PrimaryReadBudget;
import io.github.kiravideo.task.ProcessingTasks;
import io.github.kiravideo.task.TaskExecutionStatus;
import io.github.kiravideo.task.TaskType;
import io.github.kiravideo.video.VideoAccess;
import io.github.kiravideo.video.VideoAiReadiness;
import io.github.kiravideo.video.VideoRow;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.async.WebAsyncUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

class SseOverloadTest {
    @Test
    void transientOverloadSendsOnlyACommentAndConfirmedRemovalClosesTheStream() throws Exception {
        var videos = mock(VideoAccess.class);
        var video = mock(VideoRow.class);
        when(video.status()).thenReturn("PUBLISHED");
        when(video.subtitleState()).thenReturn("PENDING");
        when(video.currentSubtitleTrackId()).thenReturn(null);
        when(videos.requireVisible(7, null)).thenReturn(video);
        when(videos.activeSnapshot(7)).thenThrow(new PrimaryReadBudget.Overloaded());
        var readiness = mock(VideoAiReadiness.class);
        when(readiness.forTrack(null)).thenReturn(VideoAiReadiness.Status.NOT_READY);
        var statuses = new VideoProcessingStatus(mock(ProcessingTasks.class), readiness);
        var broadcaster = new VideoEventBroadcaster(videos, statuses, new SimpleMeterRegistry());
        var events =
                new VideoEventController(
                        videos, broadcaster, session -> SessionViewers.Viewer.ANONYMOUS);
        try {
            var mvc = MockMvcBuilders.standaloneSetup(events).build();
            var result =
                    mvc.perform(get("/api/videos/7/events").accept(MediaType.TEXT_EVENT_STREAM))
                            .andExpect(request().asyncStarted())
                            .andReturn();
            String initial = result.getResponse().getContentAsString();
            verify(videos).requireVisible(7, null);
            ReflectionTestUtils.invokeMethod(broadcaster, "broadcast", 7L, false);
            assertThat(WebAsyncUtils.getAsyncManager(result.getRequest()).hasConcurrentResult())
                    .isFalse();
            assertThat(result.getResponse().getContentAsString().substring(initial.length()))
                    .contains("status check deferred")
                    .doesNotContain("event:status", "event:checked", "data:");

            doReturn(video).when(videos).activeSnapshot(7);
            when(video.hlsPrefix()).thenReturn("ready/");
            ReflectionTestUtils.invokeMethod(broadcaster, "broadcast", 7L, false);
            assertThat(result.getResponse().getContentAsString()).contains("\"hlsReady\":true");
            int confirmedLength = result.getResponse().getContentAsString().length();
            ReflectionTestUtils.invokeMethod(broadcaster, "broadcast", 7L, true);
            assertThat(result.getResponse().getContentAsString().substring(confirmedLength))
                    .contains("event:checked")
                    .doesNotContain("event:status");
            doThrow(new ResponseStatusException(HttpStatus.NOT_FOUND))
                    .when(videos)
                    .activeSnapshot(7);
            ReflectionTestUtils.invokeMethod(broadcaster, "broadcast", 7L, false);
            assertThat(WebAsyncUtils.getAsyncManager(result.getRequest()).hasConcurrentResult())
                    .isTrue();
        } finally {
            broadcaster.destroy();
        }
    }

    @Test
    void unavailableAndFailedProductsAreNotReportedAsPerpetuallyPending() {
        var video = mock(VideoRow.class);
        when(video.sourceUploadId()).thenReturn(3L);
        when(video.hlsPrefix()).thenReturn("ready/");
        when(video.subtitleState()).thenReturn("READY");
        var ai = mock(VideoAiReadiness.class);
        var missing = new VideoAiReadiness.Status(false, false);
        var unavailable = VideoProcessingStatus.processing(video, ai, missing, Map.of());
        assertThat(unavailable.summary()).isEqualTo("UNAVAILABLE");
        assertThat(unavailable.questions()).isEqualTo("UNAVAILABLE");
        when(ai.summaryAvailable()).thenReturn(true);
        when(ai.questionsAvailable()).thenReturn(true);
        var failed =
                VideoProcessingStatus.processing(
                        video,
                        ai,
                        missing,
                        Map.of(
                                TaskType.SUMMARIZE,
                                TaskExecutionStatus.FAILED,
                                TaskType.INDEX_SUBTITLES,
                                TaskExecutionStatus.CANCELLED));
        assertThat(failed.summary()).isEqualTo("FAILED");
        assertThat(failed.questions()).isEqualTo("FAILED");
        var pending =
                VideoProcessingStatus.processing(
                        video,
                        ai,
                        missing,
                        Map.of(
                                TaskType.SUMMARIZE,
                                TaskExecutionStatus.RUNNING,
                                TaskType.INDEX_SUBTITLES,
                                TaskExecutionStatus.WAIT_RETRY));
        assertThat(pending.summary()).isEqualTo("PENDING");
    }
}
