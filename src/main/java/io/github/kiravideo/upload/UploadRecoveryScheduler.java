package io.github.kiravideo.upload;

import io.github.kiravideo.infra.storage.ObjectStorage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
@Profile("!worker")
class UploadRecoveryScheduler {
    private static final Logger log = LoggerFactory.getLogger(UploadRecoveryScheduler.class);

    private final UploadRepository uploads;
    private final UploadSessionService sessions;
    private final UploadMergeService merges;
    private final ObjectStorage storage;

    UploadRecoveryScheduler(
            UploadRepository uploads,
            UploadSessionService sessions,
            UploadMergeService merges,
            ObjectStorage storage) {
        this.uploads = uploads;
        this.sessions = sessions;
        this.merges = merges;
        this.storage = storage;
    }

    void recover() {
        recoverInitializations();
        expireUploads();
        recoverMerges();
        cleanUploads();
    }

    private void recoverInitializations() {
        for (var session : uploads.recoverableInitializations()) {
            try {
                sessions.recoverInitialization(session.id());
            } catch (RuntimeException error) {
                logStorageFailure(session, error);
            }
        }
    }

    private void expireUploads() {
        for (long videoId : uploads.videosWithExpiredUploads()) {
            sessions.expireForVideo(videoId);
        }
    }

    private void recoverMerges() {
        for (var session : uploads.recoverableMerges()) {
            try {
                merges.recoverMerge(session.id());
            } catch (RuntimeException error) {
                log.warn(
                        "Upload merge recovery failed for session {}, error type {}",
                        session.id(),
                        error.getClass().getSimpleName());
            }
        }
    }

    private void cleanUploads() {
        for (var session : uploads.pendingCleanup()) {
            try {
                if (session.storageUploadId() != null) {
                    storage.abortUpload(session.objectKey(), session.storageUploadId());
                }
                for (var storageUploadId : storage.pendingUploads(session.objectKey())) {
                    storage.abortUpload(session.objectKey(), storageUploadId);
                }
                storage.delete(session.objectKey());
                uploads.cleaned(session.id());
            } catch (RuntimeException error) {
                logStorageFailure(session, error);
            }
        }
    }

    private void logStorageFailure(UploadSession session, Exception error) {
        log.warn(
                "Object storage operation failed for upload session {}, error type {}",
                session.id(),
                error.getClass().getSimpleName());
    }

    @Configuration(proxyBeanMethods = false)
    @Profile("!worker")
    @ConditionalOnProperty(name = "kiravideo.features.upload-recovery", havingValue = "true")
    static class Scheduling {
        @Bean
        ScheduledRecovery scheduledRecovery(UploadRecoveryScheduler scheduler) {
            return new ScheduledRecovery(scheduler);
        }
    }

    private record ScheduledRecovery(UploadRecoveryScheduler recovery) {
        @Scheduled(fixedDelayString = "${kiravideo.upload.recovery-interval:PT10S}")
        void run() {
            recovery.recover();
        }
    }
}
