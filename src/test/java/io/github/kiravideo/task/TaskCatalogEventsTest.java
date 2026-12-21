package io.github.kiravideo.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.kiravideo.video.VideoCatalogChanged;
import io.github.kiravideo.video.VideoLocks;
import io.github.kiravideo.video.VideoVisibilityChanged;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;
import java.util.List;

class TaskCatalogEventsTest {
    private final TaskRepository repository = mock(TaskRepository.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final TaskExecution execution = new TaskExecution(1, 7, TaskType.TRANSCODE, 3, 1, 1, 1);
    private final VideoLocks videos = mock(VideoLocks.class);
    private final ProcessingTasks tasks =
            new ProcessingTasks(
                    repository,
                    videos,
                    new TaskSettings(
                            Duration.ofSeconds(90),
                            Duration.ofSeconds(30),
                            3,
                            List.of(Duration.ofSeconds(30), Duration.ofMinutes(2)),
                            Duration.ofSeconds(30),
                            Duration.ofSeconds(5),
                            Duration.ofSeconds(5),
                            1,
                            2),
                    events,
                    mock(PlatformTransactionManager.class));

    @Test
    void executionProgressAndVisibilityHintsDoNotRegisterCatalogRefresh() {
        when(repository.findExecution(1)).thenReturn(execution);
        when(videos.lockCurrent(
                        execution.videoId(), VideoLocks.Input.SOURCE, execution.inputVersion()))
                .thenReturn(new VideoLocks.CurrentVersion(true));
        when(repository.claim(
                        anyLong(), org.mockito.ArgumentMatchers.anyInt(), anyString(), anyLong()))
                .thenReturn(execution);
        when(repository.fail(any(), anyString(), any())).thenReturn(true);
        when(repository.lockExpired()).thenReturn(List.of(execution));
        when(repository.lockDueRetries()).thenReturn(List.of(execution));
        tasks.claimForExecution(1, 1, "worker");
        tasks.fail(execution, "NETWORK", TaskSettings.Retry.STANDARD);
        tasks.recoverExpired();
        tasks.activateDueRetries();
        tasks.onVideoVisibilityChanged(new VideoVisibilityChanged(7));
        verify(events, times(5)).publishEvent(isA(ProcessingTasks.TaskStatusCommitted.class));
        verify(events, never()).publishEvent(isA(VideoCatalogChanged.class));
    }

    @Test
    void onlyAValidPublicProductCommitRegistersCatalogRefresh() {
        when(videos.lockCurrent(
                        execution.videoId(), VideoLocks.Input.SOURCE, execution.inputVersion()))
                .thenReturn(new VideoLocks.CurrentVersion(true));
        when(repository.lockValidExecution(execution)).thenReturn(true);
        when(repository.succeed(execution, null)).thenReturn(true);
        assertThat(tasks.commit(execution, () -> {})).isTrue();
        verify(events, times(1)).publishEvent(new VideoCatalogChanged(7));

        clearInvocations(events);
        when(videos.lockCurrent(
                        execution.videoId(), VideoLocks.Input.SOURCE, execution.inputVersion()))
                .thenReturn(new VideoLocks.CurrentVersion(false));
        assertThat(tasks.commit(execution, () -> {})).isTrue();
        verify(events, never()).publishEvent(isA(VideoCatalogChanged.class));

        clearInvocations(events);
        when(videos.lockCurrent(
                        execution.videoId(), VideoLocks.Input.SOURCE, execution.inputVersion()))
                .thenReturn(new VideoLocks.CurrentVersion(true));
        when(repository.succeed(execution, null)).thenReturn(false);
        assertThatThrownBy(() -> tasks.commit(execution, () -> {}))
                .isInstanceOf(ProcessingTasks.ExpiredTaskCommit.class);
        verifyNoInteractions(events);
    }
}
