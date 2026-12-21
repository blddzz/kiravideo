package io.github.kiravideo.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.kiravideo.infra.storage.ObjectStorage;
import io.github.kiravideo.task.PermanentTaskFailure;
import io.github.kiravideo.task.ProcessingTasks;
import io.github.kiravideo.task.TaskExecution;
import io.github.kiravideo.task.TaskType;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class HlsOutputUploadTest {

    private static final TaskExecution EXECUTION =
            new TaskExecution(1, 2, TaskType.TRANSCODE, 3, 1, 1, 1);
    private static final String PREFIX = "hls/2/1/1/";

    private final ProcessingTasks tasks = mock(ProcessingTasks.class);
    private final ObjectStorage storage = mock(ObjectStorage.class);

    @Test
    void overlapsWritesWithinTheConfiguredLimit() throws Exception {
        when(tasks.isExecutionActive(EXECUTION)).thenReturn(true);
        var inFlight = new AtomicInteger();
        var maximum = new AtomicInteger();
        var firstPair = new CountDownLatch(2);
        doAnswer(
                        call -> {
                            maximum.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                            try {
                                firstPair.countDown();
                                assertThat(firstPair.await(5, TimeUnit.SECONDS)).isTrue();
                                return null;
                            } finally {
                                inFlight.decrementAndGet();
                            }
                        })
                .when(storage)
                .put(anyString(), anyString(), any(Path.class));

        upload(2)
                .write(
                        EXECUTION,
                        PREFIX,
                        List.of(
                                Path.of("high-00000.ts"),
                                Path.of("low-00000.ts"),
                                Path.of("master.m3u8"),
                                Path.of("cover.jpg")));

        assertThat(maximum.get()).isEqualTo(2);
        assertThat(inFlight.get()).isZero();
        verify(tasks, times(4)).isExecutionActive(EXECUTION);
        verify(storage).put(PREFIX + "high-00000.ts", "video/mp2t", Path.of("high-00000.ts"));
        verify(storage)
                .put(
                        PREFIX + "master.m3u8",
                        "application/vnd.apple.mpegurl",
                        Path.of("master.m3u8"));
        verify(storage).put(PREFIX + "cover.jpg", "image/jpeg", Path.of("cover.jpg"));
    }

    @Test
    void stopsSchedulingOnFailureAndPreservesStaleExecutionSignal() {
        Path first = Path.of("high-00000.ts");
        when(tasks.isExecutionActive(EXECUTION)).thenReturn(false);
        assertThatThrownBy(() -> upload(2).write(EXECUTION, PREFIX, List.of(first)))
                .isInstanceOf(PermanentTaskFailure.class)
                .hasMessage("STALE_EXECUTION");
        verifyNoInteractions(storage);

        when(tasks.isExecutionActive(EXECUTION)).thenReturn(true);
        var failure = new IllegalStateException("storage failure");
        doThrow(failure).when(storage).put(PREFIX + "high-00000.ts", "video/mp2t", first);
        assertThatThrownBy(
                        () ->
                                upload(1)
                                        .write(
                                                EXECUTION,
                                                PREFIX,
                                                List.of(first, Path.of("master.m3u8"))))
                .isSameAs(failure);
        verify(storage, times(1)).put(anyString(), anyString(), any(Path.class));
    }

    private HlsOutputUpload upload(int concurrency) {
        return new HlsOutputUpload(
                storage,
                tasks,
                new MediaSettings(
                        "ffmpeg",
                        "ffprobe",
                        Duration.ofMinutes(20),
                        concurrency,
                        Duration.ofMinutes(15)));
    }
}
