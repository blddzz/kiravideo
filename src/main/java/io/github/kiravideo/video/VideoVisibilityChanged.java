package io.github.kiravideo.video;

/** Visibility changed inside a transaction. Subscribers can observe it after commit. */
public record VideoVisibilityChanged(long videoId) {}
