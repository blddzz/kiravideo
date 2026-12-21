package io.github.kiravideo.upload;

import io.github.kiravideo.infra.storage.ObjectStorage;

import java.time.Instant;

record UploadSession(
        long id,
        long videoId,
        long fileSize,
        String sha256,
        long partSize,
        String objectKey,
        String storageUploadId,
        Status status,
        Instant expiresAt,
        boolean unexpired) {

    int partCount() {
        return Math.toIntExact(Math.ceilDiv(fileSize, partSize));
    }

    long partLength(int number) {
        return Math.min(partSize, fileSize - (number - 1L) * partSize);
    }

    boolean isValidPart(ObjectStorage.Part part) {
        return part != null
                && part.partNumber() >= 1
                && part.partNumber() <= partCount()
                && part.size() == partLength(part.partNumber());
    }

    enum Status {
        INITIALIZING,
        UPLOADING,
        MERGING,
        COMPLETED,
        CANCELLED,
        EXPIRED,
        FAILED
    }
}
