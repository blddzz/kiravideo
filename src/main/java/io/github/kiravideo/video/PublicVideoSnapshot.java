package io.github.kiravideo.video;

/** Minimal published metadata shared across public read endpoints; internal fields stay server-side. */
public record PublicVideoSnapshot(
        VideoView view,
        String hlsPrefix,
        Long sourceUploadId,
        Long currentSubtitleTrackId,
        boolean generatedCoverReady,
        boolean hasCustomCover) {}
