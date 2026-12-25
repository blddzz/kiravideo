package io.github.kiravideo.video;

/** Read-time video projection returned by {@link VideoQueryService#readable(long, Long)}. */
public record ReadableVideo(
        long id,
        String hlsPrefix,
        Long sourceUploadId,
        Long currentSubtitleTrackId,
        String subtitleState,
        boolean generatedCoverReady,
        boolean hasCustomCover,
        VideoAiReadiness.Status snapshotReadiness) {

    public boolean cached() {
        return snapshotReadiness != null;
    }

    static ReadableVideo fromSnapshot(PublicVideoSnapshot snapshot) {
        var view = snapshot.view();
        return new ReadableVideo(
                view.id(),
                snapshot.hlsPrefix(),
                snapshot.sourceUploadId(),
                snapshot.currentSubtitleTrackId(),
                view.subtitleState(),
                snapshot.generatedCoverReady(),
                snapshot.hasCustomCover(),
                new VideoAiReadiness.Status(view.aiReady(), view.questionsReady()));
    }

    static ReadableVideo fromLive(VideoRow video) {
        return new ReadableVideo(
                video.id(),
                video.hlsPrefix(),
                video.sourceUploadId(),
                video.currentSubtitleTrackId(),
                video.subtitleState(),
                video.generatedCoverReady(),
                false,
                null);
    }
}
