package io.github.kiravideo.upload;

import static io.github.kiravideo.upload.UploadLeaseLifecycle.LockScope;
import static io.github.kiravideo.upload.UploadSession.Status.*;

import io.github.kiravideo.infra.storage.ObjectStorage;
import io.github.kiravideo.task.ProcessingTasks;
import io.github.kiravideo.video.VideoArtifactReferences;
import io.github.kiravideo.video.VideoCatalogChanged;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@Service
@Profile("!worker")
class UploadMergeService {
    private static final Logger log = LoggerFactory.getLogger(UploadMergeService.class);

    private final UploadRepository uploads;
    private final VideoArtifactReferences references;
    private final ObjectStorage storage;
    private final ProcessingTasks tasks;
    private final UploadSettings settings;
    private final UploadLeaseLifecycle lifecycle;
    private final ApplicationEventPublisher events;

    UploadMergeService(
            UploadRepository uploads,
            VideoArtifactReferences references,
            ObjectStorage storage,
            ProcessingTasks tasks,
            UploadSettings settings,
            UploadLeaseLifecycle lifecycle,
            ApplicationEventPublisher events) {
        this.uploads = uploads;
        this.references = references;
        this.storage = storage;
        this.tasks = tasks;
        this.settings = settings;
        this.lifecycle = lifecycle;
        this.events = events;
    }

    Completion complete(long id, long authorId) {
        return complete(id, LockScope.ownedBy(authorId));
    }

    Completion recoverMerge(long sessionId) {
        return complete(sessionId, LockScope.activeSystem());
    }

    Completion queueCompletion(long id, long authorId) {
        return lifecycle.inSessionTransaction(
                "upload-queue",
                id,
                LockScope.ownedBy(authorId),
                (video, session) -> {
                    uploads.queueMerge(id);
                    return new Completion(uploads.requireWriteSession(id), List.of());
                });
    }

    private Completion complete(long id, LockScope scope) {
        String token = UUID.randomUUID().toString();
        var claim =
                lifecycle.inSessionTransaction(
                        "upload-claim",
                        id,
                        scope,
                        (video, session) -> {
                            boolean acquired =
                                    uploads.claimMerge(
                                            session.id(),
                                            token,
                                            settings.operationLease().toSeconds());
                            return new Claim(uploads.requireWriteSession(session.id()), acquired);
                        });
        if (!claim.acquired()) {
            return new Completion(claim.session(), List.of());
        }
        var session = claim.session();
        var result =
                lifecycle.withHeartbeat(
                        settings.operationLease(),
                        () ->
                                uploads.renewMerge(
                                        session.id(), token, settings.operationLease().toSeconds()),
                        () -> merge(session));
        return lifecycle.writebackOrDefer(
                "upload-result",
                session.id(),
                session.videoId(),
                scope,
                video -> {
                    if (result.next() == MERGING
                            || !uploads.finish(session.id(), MERGING, token, result.next())) {
                        return new Completion(uploads.requireWriteSession(session.id()), List.of());
                    }
                    if (result.next() == COMPLETED) {
                        if (!references.bindOriginal(
                                session.videoId(), session.id(), session.objectKey())) {
                            throw conflict("该投稿已有原片");
                        }
                        tasks.registerInitial(session.videoId(), session.id());
                        if ("PUBLISHED".equals(video.status())) {
                            events.publishEvent(new VideoCatalogChanged(session.videoId()));
                        }
                    }
                    return new Completion(
                            uploads.requireWriteSession(session.id()), result.missingParts());
                },
                () -> new Completion(session, List.of()));
    }

    private MergeResult merge(UploadSession session) {
        try {
            var existing = storage.stat(session.objectKey());
            if (existing.isEmpty()) {
                if (!session.unexpired()) {
                    return new MergeResult(EXPIRED, List.of());
                }
                var uploaded =
                        storage.parts(session.objectKey(), session.storageUploadId()).stream()
                                .collect(
                                        Collectors.toMap(
                                                ObjectStorage.Part::partNumber, part -> part));
                var expected = IntStream.rangeClosed(1, session.partCount()).boxed().toList();
                var missing =
                        expected.stream()
                                .filter(number -> !session.isValidPart(uploaded.get(number)))
                                .toList();
                if (!missing.isEmpty()) {
                    return new MergeResult(UPLOADING, missing);
                }
                storage.completeUpload(
                        session.objectKey(),
                        session.storageUploadId(),
                        expected.stream().map(uploaded::get).toList());
                existing = storage.stat(session.objectKey());
            }
            if (existing.isEmpty()) {
                return new MergeResult(MERGING, List.of());
            }
            return new MergeResult(
                    matchesOriginal(session, existing.get()) ? COMPLETED : FAILED, List.of());
        } catch (IOException | RuntimeException error) {
            logStorageFailure(session, error);
            return new MergeResult(MERGING, List.of());
        }
    }

    private boolean matchesOriginal(UploadSession session, ObjectStorage.ObjectInfo object)
            throws IOException {
        if (object.size() != session.fileSize()
                || !session.sha256().equals(object.metadata().get("sha256"))) {
            return false;
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        try (var input = new DigestInputStream(storage.open(session.objectKey()), digest)) {
            return input.transferTo(OutputStream.nullOutputStream()) == session.fileSize()
                    && session.sha256().equals(HexFormat.of().formatHex(digest.digest()));
        }
    }

    private ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    private void logStorageFailure(UploadSession session, Exception error) {
        log.warn(
                "Object storage operation failed for upload session {}, error type {}",
                session.id(),
                error.getClass().getSimpleName());
    }

    record Completion(UploadSession session, List<Integer> missingParts) {}

    private record Claim(UploadSession session, boolean acquired) {}

    private record MergeResult(UploadSession.Status next, List<Integer> missingParts) {}
}
