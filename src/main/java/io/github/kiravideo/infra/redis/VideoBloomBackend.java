package io.github.kiravideo.infra.redis;

import java.time.Duration;
import java.util.List;

/** Narrow typed adapter seam hiding Redisson types, Lua probe codes, and Bloom bitmap layout. */
public interface VideoBloomBackend {
    enum Probe {
        POSSIBLE,
        DEFINITELY_MISSING,
        NEGATIVE_CACHED,
        UNTRUSTED
    }

    interface Generation {
        String namespace();

        long upperId();

        long builtAt();
    }

    interface BuildSession {
        void add(List<Long> ids);
    }

    /** Returns the active manifest, or {@code null} when absent or malformed. */
    Generation active(String namespace);

    Probe probe(Generation generation, long videoId);

    boolean isGenerationHealthy(Generation generation);

    boolean rememberMissing(Generation generation, long videoId);

    boolean withBuildLock(String namespace, Duration lease, Runnable work);

    BuildSession beginBuild(String namespace, long upperId);

    boolean publish(BuildSession session, Generation previous);
}
