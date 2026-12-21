package io.github.kiravideo.video;

import java.util.Collection;
import java.util.Map;

public interface VideoAiReadiness {

    Status get(long trackId);

    Map<Long, Status> getAll(Collection<Long> trackIds);

    default boolean enabled() {
        return true;
    }

    default Status forTrack(Long trackId) {
        return trackId == null ? Status.NOT_READY : get(trackId);
    }

    default boolean questionsAvailable() {
        return false;
    }

    default boolean summaryAvailable() {
        return false;
    }

    record Status(boolean aiReady, boolean questionsReady) {
        public static final Status NOT_READY = new Status(false, false);
    }
}
