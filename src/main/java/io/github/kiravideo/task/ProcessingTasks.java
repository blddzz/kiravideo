package io.github.kiravideo.task;

import io.github.kiravideo.video.VideoCatalogChanged;
import io.github.kiravideo.video.VideoDeleted;
import io.github.kiravideo.video.VideoLocks;
import io.github.kiravideo.video.VideoVisibilityChanged;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

@Service
@EnableConfigurationProperties(TaskSettings.class)
public class ProcessingTasks {

    private final TaskRepository repository;
    private final VideoLocks videos;
    private final TaskSettings settings;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate cleanupSnapshot;

    ProcessingTasks(
            TaskRepository repository,
            VideoLocks videos,
            TaskSettings settings,
            ApplicationEventPublisher events,
            PlatformTransactionManager transactions) {
        this.repository = repository;
        this.videos = videos;
        this.settings = settings;
        this.events = events;
        this.cleanupSnapshot = new TransactionTemplate(transactions);
        cleanupSnapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        cleanupSnapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        cleanupSnapshot.setReadOnly(true);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void registerInitial(long videoId, long sourceUploadId) {
        repository.register(videoId, TaskType.TRANSCODE, sourceUploadId);
        repository.register(videoId, TaskType.TRANSCRIBE, sourceUploadId);
        statusCommitted(videoId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void registerSubtitleFollowups(long videoId, long trackId) {
        repository.register(videoId, TaskType.SUMMARIZE, trackId);
        repository.register(videoId, TaskType.INDEX_SUBTITLES, trackId);
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onVideoDeleted(VideoDeleted event) {
        cancelForVideo(event.videoId());
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onVideoVisibilityChanged(VideoVisibilityChanged event) {
        statusCommitted(event.videoId());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelForVideo(long videoId) {
        repository.cancel(videoId);
    }

    public List<TaskStatus> statusForVideo(long videoId) {
        return repository.findStatus(videoId);
    }

    public Map<TaskType, TaskExecutionStatus> currentStates(long videoId, Long source, Long track) {
        return currentStates(videoId, source, track, "task-status");
    }

    public Map<TaskType, TaskExecutionStatus> currentStates(
            long videoId, Long source, Long track, String readKind) {
        return source == null && track == null
                ? Map.of()
                : repository.currentStates(videoId, source, track, readKind);
    }

    public boolean isExecutionActive(TaskExecution execution) {
        return repository.isExecutionActive(execution);
    }

    public Set<ExecutionKey> activeExecutions(Collection<ExecutionKey> candidates) {
        return candidates == null || candidates.isEmpty()
                ? Set.of()
                : repository.activeExecutions(candidates);
    }

    public <T> List<T> inactiveCandidates(
            Supplier<List<T>> selectCandidates, Function<T, ExecutionKey> executionKey) {
        return cleanupSnapshot.execute(
                status -> {
                    // Compare leases against the time before the candidate read. A lease can
                    // expire after publication while the snapshot still sees the running task.
                    var leaseCheckTime = repository.leaseCheckTime();
                    var candidates = selectCandidates.get();
                    var active =
                            repository.activeExecutions(
                                    candidates.stream().map(executionKey).toList(), leaseCheckTime);
                    return candidates.stream()
                            .filter(candidate -> !active.contains(executionKey.apply(candidate)))
                            .toList();
                });
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    TaskExecution claimForExecution(long taskId, int deliveryRound, String workerId) {
        var task = repository.findExecution(taskId);
        if (task == null
                || task.deliveryRound() != deliveryRound
                || lockCurrentVideo(task) == null) {
            return null;
        }
        var execution =
                repository.claim(
                        taskId, deliveryRound, workerId, TaskSettings.micros(settings.lease()));
        if (execution != null) {
            statusCommitted(execution.videoId());
        }
        return execution;
    }

    boolean renew(TaskExecution execution) {
        return repository.renew(execution, TaskSettings.micros(settings.lease()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    boolean commit(TaskExecution execution, TaskResult result) {
        var video = lockCurrentVideo(execution);
        if (video == null || !repository.lockValidExecution(execution)) {
            return false;
        }
        result.commit();
        if (!repository.succeed(execution, result.reference())) {
            // The lease may expire while the handler writes its DB result. Roll back all its
            // writes.
            throw new ExpiredTaskCommit();
        }
        statusCommitted(execution.videoId());
        if (video.published()) {
            events.publishEvent(new VideoCatalogChanged(execution.videoId()));
        }
        return true;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    boolean fail(TaskExecution execution, String errorCode, TaskSettings.Retry retry) {
        boolean updated =
                repository.fail(
                        execution, errorCode, settings.retryMicros(execution.attempt(), retry));
        if (updated) {
            statusCommitted(execution.videoId());
        }
        return updated;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    void recoverExpired() {
        for (var execution : repository.lockExpired()) {
            repository.recoverExpired(
                    execution,
                    settings.retryMicros(execution.attempt(), TaskSettings.Retry.STANDARD));
            statusCommitted(execution.videoId());
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    void activateDueRetries() {
        for (var execution : repository.lockDueRetries()) {
            repository.activateRetry(execution);
            statusCommitted(execution.videoId());
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    TaskRepository.DeliveryClaim claimForDelivery() {
        return repository.claimDelivery(
                UUID.randomUUID().toString(), TaskSettings.micros(settings.deliveryLease()));
    }

    boolean finishDelivery(TaskRepository.DeliveryClaim claim, boolean confirmed) {
        return repository.finishDelivery(
                claim, confirmed, TaskSettings.micros(settings.deliveryRetryDelay()));
    }

    private VideoLocks.CurrentVersion lockCurrentVideo(TaskExecution execution) {
        var input =
                execution.type().usesSourceUpload()
                        ? VideoLocks.Input.SOURCE
                        : VideoLocks.Input.SUBTITLES;
        return videos.lockCurrent(execution.videoId(), input, execution.inputVersion());
    }

    private void statusCommitted(long videoId) {
        events.publishEvent(new TaskStatusCommitted(videoId));
    }

    public record ExecutionKey(long taskId, long executionId) {}

    record TaskStatusCommitted(long videoId) {}

    static final class ExpiredTaskCommit extends RuntimeException {}
}
