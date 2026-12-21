package io.github.kiravideo.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.kiravideo.infra.database.CriticalWrites;
import io.github.kiravideo.infra.storage.ObjectStorage;
import io.github.kiravideo.task.ProcessingTasks;
import io.github.kiravideo.video.VideoAccess;
import io.github.kiravideo.video.VideoArtifactReferences;
import io.github.kiravideo.video.VideoRow;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

class UploadLeaseLifecycleTest {

    private static final long PART_SIZE = 8L * 1024 * 1024;

    private static UploadSession session(long id, long videoId, UploadSession.Status status) {
        return new UploadSession(
                id,
                videoId,
                3L,
                "a".repeat(64),
                PART_SIZE,
                "originals/" + videoId + "/file.mp4",
                "storage-upload-" + id,
                status,
                Instant.parse("2026-12-08T00:00:00Z"),
                true);
    }

    private static CriticalWrites criticalWrites(PlatformTransactionManager manager) {
        return new CriticalWrites(manager, new SimpleMeterRegistry(), 1, 1, 3);
    }

    private static UploadSettings defaultSettings() {
        return new UploadSettings(
                524_288_000L,
                PART_SIZE,
                Duration.ofHours(24),
                Duration.ofMinutes(2),
                Duration.ofMinutes(10));
    }

    private static PlatformTransactionManager succeedingTransactions() {
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenAnswer(ignored -> new SimpleTransactionStatus());
        return manager;
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void withHeartbeatSchedulesAtOneThirdLeaseWithMinimumFloorAndCancelsOnReturnAndFailure() {
        var uploads = mock(UploadRepository.class);
        var videos = mock(VideoAccess.class);
        var scheduler = mock(TaskScheduler.class);
        ScheduledFuture firstFuture = mock(ScheduledFuture.class);
        ScheduledFuture secondFuture = mock(ScheduledFuture.class);
        when(scheduler.scheduleWithFixedDelay(
                        any(Runnable.class), any(Instant.class), any(Duration.class)))
                .thenReturn(firstFuture, secondFuture);

        var lifecycle =
                new UploadLeaseLifecycle(
                        uploads, videos, criticalWrites(succeedingTransactions()), scheduler);

        Instant before = Instant.now();
        String result = lifecycle.withHeartbeat(Duration.ofMinutes(2), () -> {}, () -> "merged-ok");
        Instant after = Instant.now();

        assertThat(result).isEqualTo("merged-ok");
        var startCaptor = ArgumentCaptor.forClass(Instant.class);
        var delayCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(scheduler)
                .scheduleWithFixedDelay(
                        any(Runnable.class), startCaptor.capture(), delayCaptor.capture());
        assertThat(delayCaptor.getValue()).isEqualTo(Duration.ofSeconds(40));
        assertThat(startCaptor.getValue()).isBetween(before.plusSeconds(40), after.plusSeconds(40));
        verify(firstFuture).cancel(false);

        assertThatThrownBy(
                        () ->
                                lifecycle.withHeartbeat(
                                        Duration.ofMillis(300),
                                        () -> {},
                                        () -> {
                                            throw new IllegalStateException("storage boom");
                                        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("storage boom");

        var secondDelayCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(scheduler, org.mockito.Mockito.times(2))
                .scheduleWithFixedDelay(
                        any(Runnable.class), any(Instant.class), secondDelayCaptor.capture());
        assertThat(secondDelayCaptor.getAllValues().get(1)).isEqualTo(Duration.ofMillis(200));
        verify(secondFuture).cancel(false);
    }

    @Test
    void enforcesVideoFirstLockThenExpireUnfinishedAcrossOwnedAndSystemScopes() {
        var uploads = mock(UploadRepository.class);
        var videos = mock(VideoAccess.class);
        var scheduler = mock(TaskScheduler.class);
        var lifecycle =
                new UploadLeaseLifecycle(
                        uploads, videos, criticalWrites(succeedingTransactions()), scheduler);

        var ownedVideo = new VideoRow();
        var systemVideo = new VideoRow();
        when(videos.lockOwned(101L, 7L)).thenReturn(ownedVideo);
        when(videos.lockActive(102L)).thenReturn(systemVideo);
        var mergingSession = session(55L, 102L, UploadSession.Status.MERGING);
        when(uploads.requireSession(55L)).thenReturn(mergingSession);

        List<String> steps = new ArrayList<>();
        var ownedResult =
                lifecycle.inVideoTransaction(
                        "upload-create",
                        101L,
                        UploadLeaseLifecycle.LockScope.ownedBy(7L),
                        video -> {
                            assertThat(video).isSameAs(ownedVideo);
                            steps.add("action");
                            return "created";
                        });
        assertThat(ownedResult).isEqualTo("created");
        assertThat(steps).containsExactly("action");

        var ownedOrder = inOrder(videos, uploads);
        ownedOrder.verify(videos).lockOwned(101L, 7L);
        ownedOrder.verify(uploads).expireUnfinished(101L);

        var systemResult =
                lifecycle.inSessionTransaction(
                        "upload-claim",
                        55L,
                        UploadLeaseLifecycle.LockScope.activeSystem(),
                        (video, session) -> {
                            assertThat(video).isSameAs(systemVideo);
                            assertThat(session).isSameAs(mergingSession);
                            return "claimed";
                        });
        assertThat(systemResult).isEqualTo("claimed");

        var systemOrder = inOrder(uploads, videos);
        systemOrder.verify(uploads).requireSession(55L);
        systemOrder.verify(videos).lockActive(102L);
        systemOrder.verify(uploads).expireUnfinished(102L);
    }

    @Test
    void writebackOrDeferReturnsFallbackOnOverloadDataAccessAndTransactionFailuresOnly()
            throws Exception {
        var uploads = mock(UploadRepository.class);
        var videos = mock(VideoAccess.class);
        var scheduler = mock(TaskScheduler.class);
        var writes = criticalWrites(succeedingTransactions());
        var lifecycle = new UploadLeaseLifecycle(uploads, videos, writes, scheduler);

        // 1. CriticalWrites.Overloaded -> deferred to fallback
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var holder =
                    executor.submit(
                            () ->
                                    writes.execute(
                                            "occupy",
                                            () -> {
                                                entered.countDown();
                                                try {
                                                    release.await(5, TimeUnit.SECONDS);
                                                } catch (InterruptedException interrupted) {
                                                    Thread.currentThread().interrupt();
                                                }
                                                return null;
                                            }));
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                String deferred =
                        lifecycle.writebackOrDefer(
                                "upload-result",
                                9L,
                                101L,
                                UploadLeaseLifecycle.LockScope.activeSystem(),
                                video -> "committed",
                                () -> "deferred-overloaded");
                assertThat(deferred).isEqualTo("deferred-overloaded");
            } finally {
                release.countDown();
            }
            holder.get(2, TimeUnit.SECONDS);
        }

        // 2. DataAccessException -> deferred to fallback
        when(videos.lockActive(101L)).thenThrow(new CannotAcquireLockException("lock timeout"));
        String deferredData =
                lifecycle.writebackOrDefer(
                        "upload-initialize",
                        9L,
                        101L,
                        UploadLeaseLifecycle.LockScope.activeSystem(),
                        video -> "committed",
                        () -> "deferred-data");
        assertThat(deferredData).isEqualTo("deferred-data");

        // 3. TransactionException -> deferred to fallback
        var failingTx = mock(PlatformTransactionManager.class);
        when(failingTx.getTransaction(any()))
                .thenThrow(new CannotCreateTransactionException("pool exhausted"));
        var txLifecycle =
                new UploadLeaseLifecycle(uploads, videos, criticalWrites(failingTx), scheduler);
        String deferredTx =
                txLifecycle.writebackOrDefer(
                        "upload-result",
                        9L,
                        101L,
                        UploadLeaseLifecycle.LockScope.activeSystem(),
                        video -> "committed",
                        () -> "deferred-tx");
        assertThat(deferredTx).isEqualTo("deferred-tx");

        // 4. Non-overload ResponseStatusException (e.g., 409 Conflict) propagates
        when(videos.lockActive(202L)).thenReturn(new VideoRow());
        assertThatThrownBy(
                        () ->
                                lifecycle.writebackOrDefer(
                                        "upload-result",
                                        9L,
                                        202L,
                                        UploadLeaseLifecycle.LockScope.activeSystem(),
                                        video -> {
                                            throw new ResponseStatusException(
                                                    HttpStatus.CONFLICT, "该投稿已有原片");
                                        },
                                        () -> "unexpected-fallback"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("该投稿已有原片");
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void mergeWritebackOverloadReturnsMergingSessionGracefullyInsteadOfHttp503() throws Exception {
        byte[] content = {1, 2, 3};
        String sha256 =
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        var uploading =
                new UploadSession(
                        41L,
                        101L,
                        content.length,
                        sha256,
                        PART_SIZE,
                        "originals/101/clip.mp4",
                        "storage-upload-41",
                        UploadSession.Status.UPLOADING,
                        Instant.parse("2026-12-08T00:00:00Z"),
                        true);
        var merging =
                new UploadSession(
                        41L,
                        101L,
                        content.length,
                        sha256,
                        PART_SIZE,
                        "originals/101/clip.mp4",
                        "storage-upload-41",
                        UploadSession.Status.MERGING,
                        Instant.parse("2026-12-08T00:00:00Z"),
                        true);

        var uploads = mock(UploadRepository.class);
        var videos = mock(VideoAccess.class);
        var references = mock(VideoArtifactReferences.class);
        var storage = mock(ObjectStorage.class);
        var tasks = mock(ProcessingTasks.class);
        var scheduler = mock(TaskScheduler.class);
        var events = mock(ApplicationEventPublisher.class);
        ScheduledFuture heartbeat = mock(ScheduledFuture.class);
        when(scheduler.scheduleWithFixedDelay(
                        any(Runnable.class), any(Instant.class), any(Duration.class)))
                .thenReturn(heartbeat);

        var writes = criticalWrites(succeedingTransactions());
        var lifecycle = new UploadLeaseLifecycle(uploads, videos, writes, scheduler);
        var merges =
                new UploadMergeService(
                        uploads, references, storage, tasks, defaultSettings(), lifecycle, events);

        when(uploads.requireSession(41L)).thenReturn(uploading);
        when(videos.lockOwned(101L, 7L)).thenReturn(new VideoRow());
        when(uploads.claimMerge(eq(41L), anyString(), eq(120L))).thenReturn(true);
        when(uploads.requireWriteSession(41L)).thenReturn(merging);
        when(storage.stat(uploading.objectKey()))
                .thenReturn(
                        Optional.of(
                                new ObjectStorage.ObjectInfo(
                                        content.length, Map.of("sha256", sha256))));

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var holderRef =
                    new java.util.concurrent.atomic.AtomicReference<
                            java.util.concurrent.Future<?>>();
            when(storage.open(uploading.objectKey()))
                    .thenAnswer(
                            ignored -> {
                                holderRef.set(
                                        executor.submit(
                                                () ->
                                                        writes.execute(
                                                                "occupy-writeback",
                                                                () -> {
                                                                    entered.countDown();
                                                                    try {
                                                                        release.await(
                                                                                5,
                                                                                TimeUnit.SECONDS);
                                                                    } catch (
                                                                            InterruptedException
                                                                                    e) {
                                                                        Thread.currentThread()
                                                                                .interrupt();
                                                                    }
                                                                    return null;
                                                                })));
                                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                                return new ByteArrayInputStream(content);
                            });

            UploadMergeService.Completion completion;
            try {
                completion = merges.complete(41L, 7L);
            } finally {
                release.countDown();
            }
            if (holderRef.get() != null) {
                holderRef.get().get(2, TimeUnit.SECONDS);
            }

            assertThat(completion.session()).isEqualTo(merging);
            assertThat(completion.missingParts()).isEmpty();
            verify(heartbeat).cancel(false);
            verify(references, never()).bindOriginal(anyLong(), anyLong(), anyString());
            verify(tasks, never()).registerInitial(anyLong(), anyLong());
        }
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void recoverMergeUsesSystemLockAndFlagsInvalidSizedPartsAsMissing() {
        var merging = session(42L, 102L, UploadSession.Status.MERGING);
        var uploadingAgain = session(42L, 102L, UploadSession.Status.UPLOADING);

        var uploads = mock(UploadRepository.class);
        var videos = mock(VideoAccess.class);
        var references = mock(VideoArtifactReferences.class);
        var storage = mock(ObjectStorage.class);
        var tasks = mock(ProcessingTasks.class);
        var scheduler = mock(TaskScheduler.class);
        var events = mock(ApplicationEventPublisher.class);
        ScheduledFuture heartbeat = mock(ScheduledFuture.class);
        when(scheduler.scheduleWithFixedDelay(
                        any(Runnable.class), any(Instant.class), any(Duration.class)))
                .thenReturn(heartbeat);

        var lifecycle =
                new UploadLeaseLifecycle(
                        uploads, videos, criticalWrites(succeedingTransactions()), scheduler);
        var merges =
                new UploadMergeService(
                        uploads, references, storage, tasks, defaultSettings(), lifecycle, events);

        when(uploads.requireSession(42L)).thenReturn(merging);
        when(videos.lockActive(102L)).thenReturn(new VideoRow());
        when(uploads.claimMerge(eq(42L), anyString(), eq(120L))).thenReturn(true);
        when(uploads.requireWriteSession(42L)).thenReturn(merging, uploadingAgain);
        when(storage.stat(merging.objectKey())).thenReturn(Optional.empty());
        when(storage.parts(merging.objectKey(), merging.storageUploadId()))
                .thenReturn(List.of(new ObjectStorage.Part(1, 2L, "wrong-size")));
        when(uploads.finish(
                        eq(42L),
                        eq(UploadSession.Status.MERGING),
                        anyString(),
                        eq(UploadSession.Status.UPLOADING)))
                .thenReturn(true);

        var completion = merges.recoverMerge(42L);

        assertThat(completion.session()).isEqualTo(uploadingAgain);
        assertThat(completion.missingParts()).containsExactly(1);
        verify(videos, never()).lockOwned(anyLong(), anyLong());
        verify(videos, org.mockito.Mockito.times(2)).lockActive(102L);
        verify(heartbeat).cancel(false);
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void sessionServiceRecoversInitializationExpiresDeletedVideoQuietlyAndFiltersConfirmedParts() {
        var initializing = session(51L, 201L, UploadSession.Status.INITIALIZING);
        var uploading =
                new UploadSession(
                        51L,
                        201L,
                        PART_SIZE + 17L,
                        "a".repeat(64),
                        PART_SIZE,
                        "originals/201/file.mp4",
                        "adopted-upload-id",
                        UploadSession.Status.UPLOADING,
                        Instant.parse("2026-12-08T00:00:00Z"),
                        true);

        var uploads = mock(UploadRepository.class);
        var videos = mock(VideoAccess.class);
        var storage = mock(ObjectStorage.class);
        var scheduler = mock(TaskScheduler.class);
        var progressCache = mock(UploadProgressCache.class);
        ScheduledFuture heartbeat = mock(ScheduledFuture.class);
        when(scheduler.scheduleWithFixedDelay(
                        any(Runnable.class), any(Instant.class), any(Duration.class)))
                .thenReturn(heartbeat);

        var lifecycle =
                new UploadLeaseLifecycle(
                        uploads, videos, criticalWrites(succeedingTransactions()), scheduler);
        var sessions =
                new UploadSessionService(
                        uploads, videos, storage, defaultSettings(), lifecycle, progressCache);

        when(uploads.requireSession(51L)).thenReturn(initializing);
        when(videos.lockActive(201L)).thenReturn(new VideoRow());
        when(uploads.claimInitialization(eq(51L), anyString(), eq(120L))).thenReturn(true);
        when(uploads.requireWriteSession(51L)).thenReturn(initializing, uploading);
        when(storage.pendingUploads(initializing.objectKey()))
                .thenReturn(List.of("adopted-upload-id", "redundant-upload-id"));

        var recovered = sessions.recoverInitialization(51L);

        assertThat(recovered).isEqualTo(uploading);
        verify(heartbeat).cancel(false);
        verify(storage).abortUpload(initializing.objectKey(), "redundant-upload-id");
        verify(storage, never()).abortUpload(initializing.objectKey(), "adopted-upload-id");

        // expireForVideo ignores 404 for deleted videos, but propagates other errors
        when(videos.lockActive(202L))
                .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "视频不存在或无权访问"));
        sessions.expireForVideo(202L);

        when(videos.lockActive(203L))
                .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, "unexpected"));
        assertThatThrownBy(() -> sessions.expireForVideo(203L))
                .isInstanceOf(ResponseStatusException.class);

        // parts() filters via UploadSession.isValidPart
        when(uploads.requireSession(51L)).thenReturn(uploading);
        when(videos.requireOwned(201L, 7L)).thenReturn(new VideoRow());
        var validPart1 = new ObjectStorage.Part(1, PART_SIZE, "e1");
        var validPart2 = new ObjectStorage.Part(2, 17L, "e2");
        var invalidSize = new ObjectStorage.Part(2, 16L, "e2-bad");
        var outOfBounds = new ObjectStorage.Part(3, 17L, "e3-oob");
        when(storage.parts(uploading.objectKey(), uploading.storageUploadId()))
                .thenReturn(List.of(validPart1, invalidSize, outOfBounds, validPart2));

        assertThat(sessions.parts(51L, 7L)).containsExactly(validPart1, validPart2);
    }

    @Test
    void recoverySchedulerDelegatesWithoutCriticalWritesOrVideoAccess() {
        var initSession = session(61L, 301L, UploadSession.Status.INITIALIZING);
        var mergeSession = session(62L, 302L, UploadSession.Status.MERGING);
        var cleanupSession = session(63L, 303L, UploadSession.Status.EXPIRED);

        var uploads = mock(UploadRepository.class);
        var sessions = mock(UploadSessionService.class);
        var merges = mock(UploadMergeService.class);
        var storage = mock(ObjectStorage.class);

        when(uploads.recoverableInitializations()).thenReturn(List.of(initSession));
        when(uploads.videosWithExpiredUploads()).thenReturn(List.of(301L, 304L));
        when(uploads.recoverableMerges()).thenReturn(List.of(mergeSession));
        when(uploads.pendingCleanup()).thenReturn(List.of(cleanupSession));
        when(storage.pendingUploads(cleanupSession.objectKey()))
                .thenReturn(List.of("orphan-upload-id"));

        var recovery = new UploadRecoveryScheduler(uploads, sessions, merges, storage);
        recovery.recover();

        verify(sessions).recoverInitialization(61L);
        verify(sessions).expireForVideo(301L);
        verify(sessions).expireForVideo(304L);
        verify(merges).recoverMerge(62L);
        verify(storage).abortUpload(cleanupSession.objectKey(), cleanupSession.storageUploadId());
        verify(storage).abortUpload(cleanupSession.objectKey(), "orphan-upload-id");
        verify(storage).delete(cleanupSession.objectKey());
        verify(uploads).cleaned(63L);
    }
}
