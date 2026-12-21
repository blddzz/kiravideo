package io.github.kiravideo.upload;

interface UploadProgressCache {
    default byte[] read(UploadSession session) {
        return null;
    }

    default void replace(UploadSession session, byte[] bits) {}
}
