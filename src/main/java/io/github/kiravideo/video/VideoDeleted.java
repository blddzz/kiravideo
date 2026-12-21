package io.github.kiravideo.video;

/** Synchronous event emitted while the deleting transaction holds the video row lock. */
public record VideoDeleted(long videoId) {}
