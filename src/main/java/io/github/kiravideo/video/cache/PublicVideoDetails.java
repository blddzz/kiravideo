package io.github.kiravideo.video.cache;

import io.github.kiravideo.video.VideoView;

import java.util.function.Function;

public interface PublicVideoDetails {
    VideoView get(long id, Long viewerId, Function<Long, VideoView> loadVisible);
}
