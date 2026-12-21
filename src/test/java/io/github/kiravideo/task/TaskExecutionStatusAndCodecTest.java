package io.github.kiravideo.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.kiravideo.video.VideoLocks;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;

import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;

class TaskExecutionStatusAndCodecTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @ParameterizedTest
    @EnumSource(
            value = TaskExecutionStatus.class,
            names = {"FAILED", "CANCELLED", "SUCCEEDED"})
    void terminalStatusesAreClassifiedAsTerminal(TaskExecutionStatus status) {
        assertThat(status.isTerminal()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(
            value = TaskExecutionStatus.class,
            names = {"PENDING", "RUNNING", "WAIT_RETRY"})
    void activeAndQueuedStatusesAreNotTerminal(TaskExecutionStatus status) {
        assertThat(status.isTerminal()).isFalse();
    }

    @Test
    void taskStatusSerializesStatusEnumAsLegacyWireString() throws Exception {
        for (TaskExecutionStatus status : TaskExecutionStatus.values()) {
            var payload = new TaskStatus(42L, TaskType.TRANSCODE, status, "ERR_CODE", 2);
            var tree = JSON.readTree(JSON.writeValueAsString(payload));
            assertThat(tree.path("id").asLong()).isEqualTo(42L);
            assertThat(tree.path("type").asString()).isEqualTo("TRANSCODE");
            assertThat(tree.path("status").asString()).isEqualTo(status.name());
            assertThat(tree.path("error").asString()).isEqualTo("ERR_CODE");
            assertThat(tree.path("attempt").asInt()).isEqualTo(2);
        }
    }

    @Test
    void deliveryMessageRoundTripsPositiveTaskIdAndDeliveryRound() {
        byte[] encoded = TaskDeliveryMessage.encode(9_876_543_210L, 42);
        assertThat(new String(encoded, StandardCharsets.UTF_8)).isEqualTo("9876543210:42");
        assertThat(TaskDeliveryMessage.decode(encoded))
                .contains(new TaskDeliveryMessage(9_876_543_210L, 42));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "12",
                "12:3:4",
                "0:1",
                "1:0",
                "-1:2",
                "2:-1",
                "abc:1",
                "1:xyz",
                " 1:2",
                "1:2 ",
                ":1",
                "1:",
                "99999999999999999999999:1",
                "1:999999999999"
            })
    void deliveryMessageRejectsMalformedPayloads(String raw) {
        assertThat(TaskDeliveryMessage.decode(raw.getBytes(StandardCharsets.UTF_8))).isEmpty();
    }

    @Test
    void deliveryMessageRejectsNullPayloadAndNonPositiveEncodeInputs() {
        assertThat(TaskDeliveryMessage.decode(null)).isEmpty();
        assertThatThrownBy(() -> TaskDeliveryMessage.encode(0L, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TaskDeliveryMessage.encode(-5L, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TaskDeliveryMessage.encode(1L, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TaskDeliveryMessage.encode(1L, -2))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void activeExecutionsShortCircuitsEmptyInputAndDelegatesNonEmptyQueries() {
        var repository = mock(TaskRepository.class);
        var tasks =
                new ProcessingTasks(
                        repository,
                        mock(VideoLocks.class),
                        new TaskSettings(
                                Duration.ofSeconds(90),
                                Duration.ofSeconds(30),
                                3,
                                List.of(Duration.ofSeconds(30)),
                                Duration.ofSeconds(30),
                                Duration.ofSeconds(5),
                                Duration.ofSeconds(5),
                                1,
                                2),
                        mock(ApplicationEventPublisher.class),
                        mock(PlatformTransactionManager.class));

        assertThat(tasks.activeExecutions(List.of())).isEmpty();
        verifyNoInteractions(repository);

        var key1 = new ProcessingTasks.ExecutionKey(10L, 2L);
        var key2 = new ProcessingTasks.ExecutionKey(11L, 3L);
        when(repository.activeExecutions(List.of(key1, key2))).thenReturn(Set.of(key1));
        assertThat(tasks.activeExecutions(List.of(key1, key2))).containsExactly(key1);

        var execution = new TaskExecution(10L, 7L, TaskType.INDEX_SUBTITLES, 20L, 1, 2L, 1);
        when(repository.isExecutionActive(execution)).thenReturn(true);
        assertThat(tasks.isExecutionActive(execution)).isTrue();
        verify(repository).isExecutionActive(execution);
    }
}
