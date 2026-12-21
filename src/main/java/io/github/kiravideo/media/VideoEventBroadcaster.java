package io.github.kiravideo.media;

import io.github.kiravideo.account.SessionViewers.Viewer;
import io.github.kiravideo.media.VideoProcessingStatus.Status;
import io.github.kiravideo.task.TaskStatus;
import io.github.kiravideo.task.VideoStatusChanged;
import io.github.kiravideo.video.VideoAccess;
import io.github.kiravideo.video.VideoRow;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Component
@Profile("!worker")
class VideoEventBroadcaster implements DisposableBean {
    private final ConcurrentHashMap<Subscription, Boolean> subscriptions =
            new ConcurrentHashMap<>();
    private final VideoAccess videos;
    private final VideoProcessingStatus statuses;
    private final MeterRegistry meters;
    private final ConcurrentHashMap<Long, Boolean> queuedVideos = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor notifications =
            new ThreadPoolExecutor(
                    2,
                    2,
                    0,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(128),
                    Thread.ofPlatform().daemon().name("video-fanout-", 0).factory(),
                    new ThreadPoolExecutor.AbortPolicy());

    VideoEventBroadcaster(
            VideoAccess videos, VideoProcessingStatus statuses, MeterRegistry meters) {
        this.videos = videos;
        this.statuses = statuses;
        this.meters = meters;
    }

    SseEmitter subscribe(long id, VideoRow video, Viewer viewer) {
        var subscription = new Subscription(id, viewer);
        var emitter = subscription.emitter;
        emitter.onCompletion(() -> subscriptions.remove(subscription));
        emitter.onTimeout(() -> subscriptions.remove(subscription));
        emitter.onError(error -> subscriptions.remove(subscription));
        subscription.start(video);
        return emitter;
    }

    @EventListener
    void updated(VideoStatusChanged event) {
        enqueue(event.videoId(), false);
    }

    @Scheduled(fixedDelayString = "${kiravideo.media.status-check-interval:PT15S}")
    void reconcile() {
        subscriptions.keySet().stream()
                .map(subscription -> subscription.videoId)
                .distinct()
                .forEach(video -> enqueue(video, true));
    }

    private void enqueue(long videoId, boolean heartbeat) {
        if (queuedVideos.putIfAbsent(videoId, true) != null) {
            return;
        }
        try {
            notifications.execute(
                    () -> {
                        try {
                            broadcast(videoId, heartbeat);
                        } finally {
                            queuedVideos.remove(videoId);
                        }
                    });
        } catch (RejectedExecutionException overloaded) {
            queuedVideos.remove(videoId);
            meters.counter("kiravideo.video.fanout", "outcome", "deferred").increment();
            // The next authoritative reconciliation covers the dropped hint.
        }
    }

    private void broadcast(long videoId, boolean heartbeat) {
        var listeners =
                subscriptions.keySet().stream()
                        .filter(subscription -> subscription.videoId == videoId)
                        .toList();
        if (listeners.isEmpty()) {
            return;
        }
        try {
            var video = videos.activeSnapshot(videoId);
            var status = statuses.snapshot(videoId, video);
            var tasksOnce = new LazyOwnerTasks(videoId);
            var viewers = new ViewerChecks();
            for (var listener : listeners) {
                listener.send(heartbeat, video, status, tasksOnce::get, viewers);
            }
            meters.counter("kiravideo.video.fanout", "outcome", "snapshot").increment();
        } catch (ResponseStatusException denied) {
            if (terminal(denied)) {
                listeners.forEach(Subscription::close);
            } else {
                defer(listeners);
            }
        } catch (DataAccessException unavailable) {
            defer(listeners);
        }
    }

    private static boolean terminal(ResponseStatusException failure) {
        return failure.getStatusCode() == HttpStatus.NOT_FOUND
                || failure.getStatusCode() == HttpStatus.FORBIDDEN
                || failure.getStatusCode() == HttpStatus.UNAUTHORIZED;
    }

    private void defer(List<Subscription> listeners) {
        meters.counter("kiravideo.video.fanout", "outcome", "read-deferred").increment();
        // No status/owner data when authority cannot be checked. Comments only keep the transport
        // alive.
        listeners.forEach(Subscription::defer);
    }

    @Override
    public void destroy() {
        notifications.shutdownNow();
        subscriptions.keySet().forEach(Subscription::close);
    }

    private record CheckedViewer(Long userId, long checkedAt) {}

    /** Lives for one video's fan-out only; slow sends cannot extend identity reuse indefinitely. */
    private final class ViewerChecks {
        private final HashMap<String, CheckedViewer> checked = new HashMap<>();

        Long resolve(Viewer viewer) {
            if (viewer.sessionId() == null) {
                return null;
            }
            var previous = checked.get(viewer.sessionId());
            if (previous != null
                    && System.nanoTime() - previous.checkedAt()
                            < TimeUnit.MILLISECONDS.toNanos(100)) {
                meters.counter("kiravideo.video.fanout.identity", "outcome", "shared").increment();
                return previous.userId();
            }
            // Timestamp before loading: slow Redis/SQL does not create a fresh reuse window
            // afterwards.
            long started = System.nanoTime();
            Long user = viewer.load().get();
            checked.put(viewer.sessionId(), new CheckedViewer(user, started));
            meters.counter("kiravideo.video.fanout.identity", "outcome", "checked").increment();
            return user;
        }
    }

    private final class Subscription {

        private final long videoId;
        private final Viewer viewer;
        private final SseEmitter emitter = new SseEmitter(Duration.ofMinutes(30).toMillis());
        private Status previous;

        private Subscription(long videoId, Viewer viewer) {
            this.videoId = videoId;
            this.viewer = viewer;
        }

        private synchronized void start(VideoRow video) {
            subscriptions.put(this, Boolean.TRUE);
            try {
                Long user = viewer.load().get();
                if (!"PUBLISHED".equals(video.status())
                        && (user == null || user != video.authorId())) {
                    close();
                    return;
                }
                var status = statuses.snapshot(videoId, video);
                Status current =
                        user != null && user == video.authorId()
                                ? status.withOwnerTasks(statuses.ownerTasks(videoId))
                                : status;
                emitter.send(
                        SseEmitter.event()
                                .name("status")
                                .data(current, MediaType.APPLICATION_JSON));
                previous = current;
            } catch (ResponseStatusException denied) {
                if (terminal(denied)) {
                    close();
                } else {
                    defer();
                }
            } catch (DataAccessException unavailable) {
                defer();
            } catch (IOException | IllegalStateException disconnected) {
                subscriptions.remove(this);
                emitter.complete();
            }
        }

        private synchronized void send(
                boolean heartbeat,
                VideoRow video,
                Status snapshot,
                Supplier<List<TaskStatus>> ownerTasks,
                ViewerChecks viewers) {
            if (!subscriptions.containsKey(this)) {
                return;
            }
            try {
                // Share only within this fan-out and for at most 100 ms; never across
                // requests/rounds.
                Long user = viewers.resolve(viewer);
                boolean owner = user != null && user == video.authorId();
                if (!"PUBLISHED".equals(video.status()) && !owner) {
                    close();
                    return;
                }
                var current = owner ? snapshot.withOwnerTasks(ownerTasks.get()) : snapshot;
                if (!current.equals(previous)) {
                    emitter.send(
                            SseEmitter.event()
                                    .name("status")
                                    .data(current, MediaType.APPLICATION_JSON));
                    previous = current;
                } else if (heartbeat) {
                    emitter.send(
                            SseEmitter.event().name("checked").data("ok", MediaType.TEXT_PLAIN));
                }
            }
            // SQL/admission failures propagate once to broadcast(), which defers the entire
            // remaining
            // round. Do not retry the same failing session/task SQL separately for every
            // subscriber.
            catch (IOException | IllegalStateException disconnected) {
                close();
            }
        }

        private synchronized void defer() {
            if (!subscriptions.containsKey(this)) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().comment("status check deferred"));
            } catch (IOException | IllegalStateException disconnected) {
                close();
            }
        }

        private void close() {
            subscriptions.remove(this);
            emitter.complete();
        }
    }

    private final class LazyOwnerTasks {
        private final long videoId;
        private List<TaskStatus> value;

        private LazyOwnerTasks(long videoId) {
            this.videoId = videoId;
        }

        private List<TaskStatus> get() {
            if (value == null) {
                value = statuses.ownerTasks(videoId);
            }
            return value;
        }
    }
}
