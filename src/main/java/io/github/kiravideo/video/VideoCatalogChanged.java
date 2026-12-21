package io.github.kiravideo.video;

/** Recorded in the same transaction as a change that can affect public read models. */
public record VideoCatalogChanged(long videoId) {}
