package io.github.kiravideo.video;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("!worker")
final class VideoViews {
    private final VideoAiReadiness readiness;

    VideoViews(VideoAiReadiness readiness) {
        this.readiness = readiness;
    }

    VideoView from(VideoRow video) {
        var ai = readiness.forTrack(video.currentSubtitleTrackId());
        return new VideoView(
                video.id(),
                video.authorId(),
                video.title(),
                video.description(),
                video.status(),
                video.sourceUploadId() != null,
                video.hlsPrefix() != null,
                "READY".equals(video.subtitleState()),
                video.subtitleState(),
                ai.aiReady(),
                ai.questionsReady(),
                video.createdAt,
                video.updatedAt);
    }
}
