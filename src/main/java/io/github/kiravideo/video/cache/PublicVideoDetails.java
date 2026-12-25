package io.github.kiravideo.video.cache;

import io.github.kiravideo.video.PublicVideoSnapshot;

import java.util.function.Supplier;

public interface PublicVideoDetails {
    Lookup get(long id, boolean guest, Supplier<Lookup> loadPublic);

    sealed interface Lookup {}

    record Published(PublicVideoSnapshot snapshot) implements Lookup {}

    /** Only shared by callers waiting for this read. Never stored in either cache. */
    record Draft(long authorId) implements Lookup {}

    enum Status implements Lookup {
        MISSING,
        BYPASS
    }
}
