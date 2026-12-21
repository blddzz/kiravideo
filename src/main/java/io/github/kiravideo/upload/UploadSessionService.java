package io.github.kiravideo.upload;

import static io.github.kiravideo.upload.UploadLeaseLifecycle.LockScope;
import static io.github.kiravideo.upload.UploadSession.Status.*;

import io.github.kiravideo.infra.storage.ObjectStorage;
import io.github.kiravideo.video.VideoAccess;
import io.github.kiravideo.video.VideoDeleted;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
@Profile("!worker")
@EnableConfigurationProperties(UploadSettings.class)
class UploadSessionService {
    private static final Logger log = LoggerFactory.getLogger(UploadSessionService.class);

    private final UploadRepository uploads;
    private final VideoAccess videos;
    private final ObjectStorage storage;
    private final UploadSettings settings;
    private final UploadLeaseLifecycle lifecycle;
    private final UploadProgressCache progressCache;

    UploadSessionService(
            UploadRepository uploads,
            VideoAccess videos,
            ObjectStorage storage,
            UploadSettings settings,
            UploadLeaseLifecycle lifecycle,
            UploadProgressCache progressCache) {
        this.uploads = uploads;
        this.videos = videos;
        this.storage = storage;
        this.settings = settings;
        this.lifecycle = lifecycle;
        this.progressCache = progressCache;
    }

    UploadSession create(
            long videoId, long authorId, String requestKey, long fileSize, String fingerprint) {
        String sha256 = fingerprint.toLowerCase(Locale.ROOT);
        String token = UUID.randomUUID().toString();
        var created =
                lifecycle.inVideoTransaction(
                        "upload-create",
                        videoId,
                        LockScope.ownedBy(authorId),
                        video -> {
                            var previous = uploads.findByRequest(videoId, requestKey);
                            if (previous.isPresent()) {
                                var session = previous.get();
                                if (session.fileSize() != fileSize
                                        || !session.sha256().equals(sha256)) {
                                    throw conflict("该请求键已用于另一个文件");
                                }
                                boolean claimed =
                                        session.status() == INITIALIZING
                                                && uploads.claimInitialization(
                                                        session.id(),
                                                        token,
                                                        settings.operationLease().toSeconds());
                                return new Created(
                                        claimed
                                                ? uploads.requireWriteSession(session.id())
                                                : session,
                                        claimed);
                            }
                            if (fileSize > settings.maxBytes()) {
                                throw new ResponseStatusException(
                                        HttpStatus.CONTENT_TOO_LARGE, "视频文件超过大小限制");
                            }
                            if (video.sourceUploadId() != null || uploads.hasActive(videoId)) {
                                throw conflict("该投稿已有原片或进行中的上传");
                            }
                            String objectKey =
                                    "originals/" + videoId + "/" + UUID.randomUUID() + ".mp4";
                            long id =
                                    uploads.insert(
                                            videoId,
                                            requestKey,
                                            fileSize,
                                            sha256,
                                            objectKey,
                                            token,
                                            settings);
                            return new Created(uploads.requireWriteSession(id), true);
                        });
        if (created.initialize()) {
            return initialize(created.session(), token);
        }
        return created.session();
    }

    UploadSession recoverInitialization(long sessionId) {
        String token = UUID.randomUUID().toString();
        var claim =
                lifecycle.inSessionTransaction(
                        "upload-initialize-claim",
                        sessionId,
                        LockScope.activeSystem(),
                        (video, session) -> {
                            boolean acquired =
                                    uploads.claimInitialization(
                                            session.id(),
                                            token,
                                            settings.operationLease().toSeconds());
                            return new Created(uploads.requireWriteSession(session.id()), acquired);
                        });
        if (claim.initialize()) {
            return initialize(claim.session(), token);
        }
        return claim.session();
    }

    void expireForVideo(long videoId) {
        try {
            lifecycle.inVideoTransaction(
                    "upload-expire", videoId, LockScope.activeSystem(), video -> {});
        } catch (ResponseStatusException error) {
            if (error.getStatusCode() != HttpStatus.NOT_FOUND) {
                throw error;
            }
        }
    }

    private UploadSession initialize(UploadSession session, String token) {
        return lifecycle.withHeartbeat(
                settings.operationLease(),
                () ->
                        uploads.renewInitialization(
                                session.id(), token, settings.operationLease().toSeconds()),
                () -> reconcileInitialization(session, token));
    }

    private UploadSession reconcileInitialization(UploadSession session, String token) {
        String storageUploadId;
        List<String> observed;
        try {
            // Exact object-key lookup: a timed-out CreateMultipartUpload may already have
            // succeeded.
            observed = storage.pendingUploads(session.objectKey());
            storageUploadId = observed.stream().sorted().findFirst().orElse(null);
            if (storageUploadId == null) {
                storageUploadId =
                        storage.startUpload(
                                session.objectKey(),
                                "video/mp4",
                                Map.of("sha256", session.sha256()));
            }
        } catch (RuntimeException error) {
            logStorageFailure(session, error);
            return lifecycle.writebackOrDefer(
                    "upload-initialize-defer",
                    session.id(),
                    session.videoId(),
                    LockScope.activeSystem(),
                    video -> {
                        uploads.deferInitialization(
                                session.id(), token, settings.operationLease().toSeconds());
                        return uploads.requireWriteSession(session.id());
                    },
                    () -> session);
        }
        String selected = storageUploadId;
        // The durable INITIALIZING row is the recovery intent. Never abort a possibly adopted ID.
        UploadSession confirmed =
                lifecycle.writebackOrDefer(
                        "upload-initialize",
                        session.id(),
                        session.videoId(),
                        LockScope.activeSystem(),
                        video -> {
                            uploads.initialized(session.id(), token, selected);
                            return uploads.requireWriteSession(session.id());
                        },
                        () -> session);
        if (confirmed.status() != INITIALIZING && confirmed.storageUploadId() != null) {
            var redundant = new java.util.HashSet<>(observed);
            redundant.add(selected);
            redundant.remove(confirmed.storageUploadId());
            for (String unused : redundant) {
                try {
                    storage.abortUpload(session.objectKey(), unused);
                } catch (RuntimeException error) {
                    logStorageFailure(session, error);
                }
            }
        }
        return confirmed;
    }

    UploadSession get(long id, long authorId) {
        var session = uploads.requireSession(id);
        videos.requireOwned(session.videoId(), authorId);
        return session;
    }

    List<ObjectStorage.Part> parts(long id, long authorId) {
        var session = requireUploading(id, authorId);
        var parts = confirmedParts(session);
        progressCache.replace(session, UploadProgress.bitmap(session, parts));
        return parts;
    }

    UploadProgress progress(long id, long authorId, boolean refresh) {
        var session = requireUploading(id, authorId);
        byte[] bitmap = refresh ? null : progressCache.read(session);
        if (bitmap == null) {
            bitmap = UploadProgress.bitmap(session, confirmedParts(session));
            progressCache.replace(session, bitmap);
        }
        return UploadProgress.from(session, bitmap);
    }

    private List<ObjectStorage.Part> confirmedParts(UploadSession session) {
        try {
            return storage.parts(session.objectKey(), session.storageUploadId()).stream()
                    .filter(session::isValidPart)
                    .toList();
        } catch (RuntimeException error) {
            logStorageFailure(session, error);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法查询已上传分片");
        }
    }

    PartSignature sign(long id, long authorId, int partNumber) {
        var session = requireUploading(id, authorId);
        if (partNumber < 1 || partNumber > session.partCount()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分片编号超出范围");
        }
        Instant expires = Instant.now().plus(settings.partSignature());
        URI url =
                storage.signPart(
                        session.objectKey(),
                        session.storageUploadId(),
                        partNumber,
                        settings.partSignature());
        return new PartSignature(url, expires);
    }

    UploadSession cancel(long id, long authorId) {
        return lifecycle.inSessionTransaction(
                "upload-cancel",
                id,
                LockScope.ownedBy(authorId),
                (video, session) -> {
                    var current = uploads.requireWriteSession(id);
                    if (current.status() == COMPLETED) {
                        throw conflict("原片已确认");
                    }
                    uploads.cancel(id);
                    return uploads.requireWriteSession(id);
                });
    }

    @EventListener
    void videoDeleted(VideoDeleted event) {
        uploads.cancelForVideo(event.videoId());
    }

    private UploadSession requireUploading(long id, long authorId) {
        var session = get(id, authorId);
        if (session.status() != UPLOADING || !session.unexpired()) {
            throw conflict("上传会话当前不可接收分片");
        }
        return session;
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

    record PartSignature(URI url, Instant expiresAt) {}

    private record Created(UploadSession session, boolean initialize) {}
}
