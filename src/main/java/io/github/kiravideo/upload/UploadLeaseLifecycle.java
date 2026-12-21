package io.github.kiravideo.upload;

import io.github.kiravideo.infra.database.CriticalWrites;
import io.github.kiravideo.video.VideoAccess;
import io.github.kiravideo.video.VideoRow;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.time.Duration;
import java.time.Instant;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

@Component
@Profile("!worker")
class UploadLeaseLifecycle {
    private static final Logger log = LoggerFactory.getLogger(UploadLeaseLifecycle.class);
    private static final long MIN_RENEWAL_MILLIS = 200L;

    private final UploadRepository uploads;
    private final VideoAccess videos;
    private final CriticalWrites writes;
    private final TaskScheduler scheduler;

    UploadLeaseLifecycle(
            UploadRepository uploads,
            VideoAccess videos,
            CriticalWrites writes,
            TaskScheduler scheduler) {
        this.uploads = uploads;
        this.videos = videos;
        this.writes = writes;
        this.scheduler = scheduler;
    }

    <T> T inVideoTransaction(
            String kind, long videoId, LockScope scope, Function<VideoRow, T> action) {
        return writes.transaction(
                kind,
                () -> {
                    var video = scope.lock(videos, videoId);
                    uploads.expireUnfinished(videoId);
                    return action.apply(video);
                });
    }

    void inVideoTransaction(String kind, long videoId, LockScope scope, Consumer<VideoRow> action) {
        inVideoTransaction(
                kind,
                videoId,
                scope,
                video -> {
                    action.accept(video);
                    return null;
                });
    }

    <T> T inSessionTransaction(
            String kind,
            long sessionId,
            LockScope scope,
            BiFunction<VideoRow, UploadSession, T> action) {
        return writes.transaction(
                kind,
                () -> {
                    var session = uploads.requireSession(sessionId);
                    var video = scope.lock(videos, session.videoId());
                    uploads.expireUnfinished(session.videoId());
                    return action.apply(video, session);
                });
    }

    <T> T withHeartbeat(Duration lease, Runnable renew, Supplier<T> work) {
        Duration renewal = renewalInterval(lease);
        var heartbeat =
                scheduler.scheduleWithFixedDelay(renew, Instant.now().plus(renewal), renewal);
        try {
            return work.get();
        } finally {
            heartbeat.cancel(false);
        }
    }

    <T> T writebackOrDefer(
            String kind,
            long sessionId,
            long videoId,
            LockScope scope,
            Function<VideoRow, T> action,
            Supplier<T> fallback) {
        try {
            return inVideoTransaction(kind, videoId, scope, action);
        } catch (DataAccessException | TransactionException | CriticalWrites.Overloaded busy) {
            log.warn(
                    "Upload writeback deferred kind={} session={} cause={}",
                    kind,
                    sessionId,
                    busy.getClass().getSimpleName());
            return fallback.get();
        }
    }

    static Duration renewalInterval(Duration lease) {
        return Duration.ofMillis(Math.max(MIN_RENEWAL_MILLIS, lease.toMillis() / 3));
    }

    sealed interface LockScope permits LockScope.OwnedBy, LockScope.ActiveSystem {
        VideoRow lock(VideoAccess videos, long videoId);

        static LockScope ownedBy(long authorId) {
            return new OwnedBy(authorId);
        }

        static LockScope activeSystem() {
            return ActiveSystem.INSTANCE;
        }

        record OwnedBy(long authorId) implements LockScope {
            @Override
            public VideoRow lock(VideoAccess videos, long videoId) {
                return videos.lockOwned(videoId, authorId);
            }
        }

        enum ActiveSystem implements LockScope {
            INSTANCE;

            @Override
            public VideoRow lock(VideoAccess videos, long videoId) {
                return videos.lockActive(videoId);
            }
        }
    }
}
