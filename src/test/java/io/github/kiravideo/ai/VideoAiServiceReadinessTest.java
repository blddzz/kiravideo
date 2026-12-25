package io.github.kiravideo.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.kiravideo.infra.database.PrimaryReadBudget;
import io.github.kiravideo.infra.database.PrimaryReads;
import io.github.kiravideo.task.ProcessingTasks;
import io.github.kiravideo.task.TaskExecutionStatus;
import io.github.kiravideo.task.TaskJdbcFixture;
import io.github.kiravideo.task.TaskType;
import io.github.kiravideo.video.ReadableVideo;
import io.github.kiravideo.video.VideoAccess;
import io.github.kiravideo.video.VideoAiReadiness;
import io.github.kiravideo.video.VideoQueryService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

class VideoAiServiceReadinessTest {

    private VideoAccess videos;
    private VideoQueryService publicVideos;
    private AiRepository repository;
    private SubtitleRepository subtitles;
    private SubtitleModels models;
    private QdrantSubtitleIndex index;
    private ProcessingTasks tasks;
    private VideoAiService service;

    @BeforeEach
    void setUp() {
        videos = mock(VideoAccess.class);
        publicVideos = mock(VideoQueryService.class);
        repository = mock(AiRepository.class);
        subtitles = mock(SubtitleRepository.class);
        models = mock(SubtitleModels.class);
        index = mock(QdrantSubtitleIndex.class);
        tasks = mock(ProcessingTasks.class);
        when(models.chatAvailable()).thenReturn(true);
        when(models.embeddingAvailable()).thenReturn(true);
        service = serviceUsing(tasks);
    }

    private VideoAiService serviceUsing(ProcessingTasks tasks) {
        return new VideoAiService(
                videos,
                publicVideos,
                repository,
                subtitles,
                models,
                index,
                new AiSettings(
                        URI.create("https://api.siliconflow.cn/v1"),
                        "model",
                        "",
                        Duration.ofSeconds(3),
                        Duration.ofMinutes(5),
                        Duration.ofSeconds(15),
                        URI.create("http://127.0.0.1:6333"),
                        "kiravideo_subtitles",
                        "",
                        20),
                () -> true,
                new PrimaryReads() {
                    @Override
                    public <T> T read(String kind, Supplier<T> sql) {
                        return sql.get();
                    }
                },
                tasks);
    }

    @ParameterizedTest
    @EnumSource(
            value = TaskExecutionStatus.class,
            names = {"FAILED", "CANCELLED", "SUCCEEDED"})
    void terminalTranscribeWithoutTrackMapsSubtitlesAndSummaryToFailed(
            TaskExecutionStatus terminal) {
        var video = video(7L, 10L, "PENDING", null);
        when(publicVideos.readable(7L, null)).thenReturn(video);
        when(tasks.currentStates(7L, 10L, null, "ai-metadata"))
                .thenReturn(Map.of(TaskType.TRANSCRIBE, terminal));

        assertThat(service.subtitles(7L, null).status()).isEqualTo(VideoAiService.Readiness.FAILED);
        assertThat(service.summary(7L, null).status()).isEqualTo(VideoAiService.Readiness.FAILED);
    }

    @ParameterizedTest
    @EnumSource(
            value = TaskExecutionStatus.class,
            names = {"PENDING", "RUNNING", "WAIT_RETRY"})
    void nonTerminalTranscribeWithoutTrackMapsSubtitlesAndSummaryToPending(
            TaskExecutionStatus active) {
        var video = video(7L, 10L, "PENDING", null);
        when(publicVideos.readable(7L, null)).thenReturn(video);
        when(tasks.currentStates(7L, 10L, null, "ai-metadata"))
                .thenReturn(Map.of(TaskType.TRANSCRIBE, active));

        assertThat(service.subtitles(7L, null).status())
                .isEqualTo(VideoAiService.Readiness.PENDING);
        assertThat(service.summary(7L, null).status()).isEqualTo(VideoAiService.Readiness.PENDING);
    }

    @ParameterizedTest
    @EnumSource(
            value = TaskExecutionStatus.class,
            names = {"FAILED", "CANCELLED", "SUCCEEDED"})
    void terminalSummarizeWithoutSummaryArtifactMapsSummaryToFailed(TaskExecutionStatus terminal) {
        var video = video(7L, 10L, "READY", 20L);
        when(publicVideos.readable(7L, null)).thenReturn(video);
        when(subtitles.summary(20L)).thenReturn(null);
        when(subtitles.indexVersion(20L)).thenReturn(null);
        when(tasks.currentStates(7L, null, 20L, "ai-metadata"))
                .thenReturn(Map.of(TaskType.SUMMARIZE, terminal));

        assertThat(service.summary(7L, null).status()).isEqualTo(VideoAiService.Readiness.FAILED);
    }

    @ParameterizedTest
    @EnumSource(
            value = TaskExecutionStatus.class,
            names = {"PENDING", "RUNNING", "WAIT_RETRY"})
    void nonTerminalSummarizeWithoutSummaryArtifactMapsSummaryToPending(
            TaskExecutionStatus active) {
        var video = video(7L, 10L, "READY", 20L);
        when(publicVideos.readable(7L, null)).thenReturn(video);
        when(subtitles.summary(20L)).thenReturn(null);
        when(subtitles.indexVersion(20L)).thenReturn(null);
        when(tasks.currentStates(7L, null, 20L, "ai-metadata"))
                .thenReturn(Map.of(TaskType.SUMMARIZE, active));

        assertThat(service.summary(7L, null).status()).isEqualTo(VideoAiService.Readiness.PENDING);
    }

    @Test
    void absentTaskStateMapsToPendingAndNoSpeechOrDisabledChatMapsToUnavailable() {
        var waiting = video(7L, 10L, "PENDING", null);
        when(publicVideos.readable(7L, null)).thenReturn(waiting);
        when(tasks.currentStates(7L, 10L, null, "ai-metadata")).thenReturn(Map.of());
        assertThat(service.subtitles(7L, null).status())
                .isEqualTo(VideoAiService.Readiness.PENDING);
        assertThat(service.summary(7L, null).status()).isEqualTo(VideoAiService.Readiness.PENDING);

        var trackReady = video(8L, 10L, "READY", 20L);
        when(publicVideos.readable(8L, null)).thenReturn(trackReady);
        when(subtitles.summary(20L)).thenReturn(null);
        when(tasks.currentStates(8L, null, 20L, "ai-metadata")).thenReturn(Map.of());
        assertThat(service.summary(8L, null).status()).isEqualTo(VideoAiService.Readiness.PENDING);

        var noSpeech = video(9L, 10L, "NO_SPEECH", null);
        when(publicVideos.readable(9L, null)).thenReturn(noSpeech);
        assertThat(service.subtitles(9L, null).status())
                .isEqualTo(VideoAiService.Readiness.UNAVAILABLE);
        assertThat(service.summary(9L, null).status())
                .isEqualTo(VideoAiService.Readiness.UNAVAILABLE);

        when(models.chatAvailable()).thenReturn(false);
        assertThat(service.summary(8L, null).status())
                .isEqualTo(VideoAiService.Readiness.UNAVAILABLE);
    }

    @Test
    void readyArtifactsReturnReadyWithoutConsultingTasks() {
        var video = video(7L, 10L, "READY", 20L);
        when(publicVideos.readable(7L, null)).thenReturn(video);
        when(subtitles.segments(20L))
                .thenReturn(List.of(new SubtitleSegment(1L, "hello", 0L, 1000L)));
        when(subtitles.summary(20L)).thenReturn(new AiSummary("overview", List.of()));
        when(subtitles.indexVersion(20L)).thenReturn("1-1");

        assertThat(service.subtitles(7L, null).status()).isEqualTo(VideoAiService.Readiness.READY);
        var summary = service.summary(7L, null);
        assertThat(summary.status()).isEqualTo(VideoAiService.Readiness.READY);
        assertThat(summary.questionsReady()).isTrue();
        verify(subtitles).indexVersion(20L);
        verifyNoInteractions(tasks, videos);
    }

    @Test
    void cachedSnapshotHidesLateSummaryAndIndexAndSkipsIndexVersionLookup() {
        when(subtitles.summary(20L))
                .thenReturn(
                        new AiSummary(
                                "post-unpublish summary",
                                List.of(new AiSummary.Chapter("secret", 0L))));
        when(subtitles.indexVersion(20L)).thenReturn("late-v2");

        var notReady =
                cachedVideo(7L, 10L, "READY", 20L, new VideoAiReadiness.Status(false, false));
        when(publicVideos.readable(7L, null)).thenReturn(notReady);
        when(tasks.currentStates(7L, null, 20L, "ai-metadata"))
                .thenReturn(Map.of(TaskType.SUMMARIZE, TaskExecutionStatus.RUNNING));
        var pending = service.summary(7L, null);
        assertThat(pending.status()).isEqualTo(VideoAiService.Readiness.PENDING);
        assertThat(pending.summary()).isNull();
        assertThat(pending.chapters()).isEmpty();
        assertThat(pending.questionsReady()).isFalse();

        // A terminal SUMMARIZE task still maps to FAILED without returning the late summary.
        when(tasks.currentStates(7L, null, 20L, "ai-metadata"))
                .thenReturn(Map.of(TaskType.SUMMARIZE, TaskExecutionStatus.SUCCEEDED));
        var failed = service.summary(7L, null);
        assertThat(failed.status()).isEqualTo(VideoAiService.Readiness.FAILED);
        assertThat(failed.summary()).isNull();
        assertThat(failed.chapters()).isEmpty();
        assertThat(failed.questionsReady()).isFalse();

        verify(subtitles, never()).summary(20L);
        verify(subtitles, never()).indexVersion(20L);

        // Model capability still gates UNAVAILABLE without reading summary, index, or tasks.
        when(models.chatAvailable()).thenReturn(false);
        var unavailable = service.summary(7L, null);
        assertThat(unavailable.status()).isEqualTo(VideoAiService.Readiness.UNAVAILABLE);
        assertThat(unavailable.summary()).isNull();
        assertThat(unavailable.questionsReady()).isFalse();
        when(models.chatAvailable()).thenReturn(true);

        // Summary already in snapshot returns summary/chapters but keeps snapshot questionsReady.
        var summaryOnly =
                cachedVideo(8L, 10L, "READY", 20L, new VideoAiReadiness.Status(true, false));
        when(publicVideos.readable(8L, null)).thenReturn(summaryOnly);
        var partial = service.summary(8L, null);
        assertThat(partial.status()).isEqualTo(VideoAiService.Readiness.READY);
        assertThat(partial.summary()).isEqualTo("post-unpublish summary");
        assertThat(partial.chapters()).containsExactly(new AiSummary.Chapter("secret", 0L));
        assertThat(partial.questionsReady()).isFalse();

        // Snapshot with both flags true skips indexVersion and still honors model availability.
        var bothReady = cachedVideo(9L, 10L, "READY", 20L, new VideoAiReadiness.Status(true, true));
        when(publicVideos.readable(9L, null)).thenReturn(bothReady);
        assertThat(service.summary(9L, null).questionsReady()).isTrue();
        when(models.embeddingAvailable()).thenReturn(false);
        assertThat(service.summary(9L, null).questionsReady()).isFalse();
        when(models.embeddingAvailable()).thenReturn(true);
        verify(subtitles, never()).indexVersion(20L);

        // Snapshot questionsReady=true without aiReady still hides late summary/chapters.
        var questionsOnly =
                cachedVideo(11L, 10L, "READY", 20L, new VideoAiReadiness.Status(false, true));
        when(publicVideos.readable(11L, null)).thenReturn(questionsOnly);
        when(tasks.currentStates(11L, null, 20L, "ai-metadata")).thenReturn(Map.of());
        var qOnly = service.summary(11L, null);
        assertThat(qOnly.status()).isEqualTo(VideoAiService.Readiness.PENDING);
        assertThat(qOnly.summary()).isNull();
        assertThat(qOnly.chapters()).isEmpty();
        assertThat(qOnly.questionsReady()).isTrue();
        verify(subtitles, never()).indexVersion(20L);
    }

    @Test
    void cachedSummaryDisappearedAfterSnapshotFallsBackToTaskStatusAndModelCapability() {
        var video = cachedVideo(7L, 10L, "READY", 20L, new VideoAiReadiness.Status(true, false));
        when(publicVideos.readable(7L, null)).thenReturn(video);
        when(subtitles.summary(20L)).thenReturn(null);
        when(tasks.currentStates(7L, null, 20L, "ai-metadata"))
                .thenReturn(Map.of(TaskType.SUMMARIZE, TaskExecutionStatus.FAILED));

        var failed = service.summary(7L, null);
        assertThat(failed.status()).isEqualTo(VideoAiService.Readiness.FAILED);
        assertThat(failed.questionsReady()).isFalse();

        when(models.chatAvailable()).thenReturn(false);
        assertThat(service.summary(7L, null).status())
                .isEqualTo(VideoAiService.Readiness.UNAVAILABLE);
        verify(subtitles, never()).indexVersion(20L);
    }

    @Test
    void restReadinessRecordsAiMetadataKindAndDefaultTaskReadsRecordTaskStatus() {
        var meters = new SimpleMeterRegistry();
        try (var fixture = new TaskJdbcFixture(new PrimaryReadBudget(meters, 1, 2))) {
            fixture.jdbc
                    .sql(
                            """
                    INSERT INTO processing_tasks VALUES
                      (1, 7, 'TRANSCRIBE', 10, 1, 'FAILED', NULL),
                      (2, 8, 'SUMMARIZE', 20, 1, 'FAILED', NULL)
                    """)
                    .update();
            var waiting = video(7L, 10L, "PENDING", null);
            var trackReady = video(8L, 10L, "READY", 20L);
            when(publicVideos.readable(7L, null)).thenReturn(waiting);
            when(publicVideos.readable(8L, null)).thenReturn(trackReady);
            var rest = serviceUsing(fixture.tasks);

            assertThat(rest.subtitles(7L, null).status())
                    .isEqualTo(VideoAiService.Readiness.FAILED);
            assertThat(rest.summary(7L, null).status()).isEqualTo(VideoAiService.Readiness.FAILED);
            assertThat(rest.summary(8L, null).status()).isEqualTo(VideoAiService.Readiness.FAILED);
            assertThat(fixture.tasks.currentStates(7L, 10L, null))
                    .containsEntry(TaskType.TRANSCRIBE, TaskExecutionStatus.FAILED);

            assertThat(
                            meters.get("kiravideo.database.read")
                                    .tag("kind", "ai-metadata")
                                    .timer()
                                    .count())
                    .isEqualTo(3);
            assertThat(
                            meters.get("kiravideo.database.read")
                                    .tag("kind", "task-status")
                                    .timer()
                                    .count())
                    .isEqualTo(1);
        }
    }

    @Test
    void questionsStillAuthorizeThroughLiveVideoAccess() {
        when(videos.requireVisible(7L, 9L)).thenThrow(VideoAccess.notFound());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.question(7L, 9L, "what?"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessage(VideoAccess.notFound().getMessage());
        verifyNoInteractions(publicVideos);
    }

    private static ReadableVideo video(
            long id, Long sourceUploadId, String subtitleState, Long trackId) {
        return cachedVideo(id, sourceUploadId, subtitleState, trackId, null);
    }

    private static ReadableVideo cachedVideo(
            long id,
            Long sourceUploadId,
            String subtitleState,
            Long trackId,
            VideoAiReadiness.Status snapshotReadiness) {
        return new ReadableVideo(
                id,
                "hls/" + id + "/",
                sourceUploadId,
                trackId,
                subtitleState,
                false,
                false,
                snapshotReadiness);
    }
}
