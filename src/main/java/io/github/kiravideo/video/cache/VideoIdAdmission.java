package io.github.kiravideo.video.cache;

public interface VideoIdAdmission {
    default void requirePossible(long videoId) {}

    default void rememberMissing(long videoId) {}

    default void fenceCreation() {}
}
