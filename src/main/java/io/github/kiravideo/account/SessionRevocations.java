package io.github.kiravideo.account;

import jakarta.servlet.http.HttpSession;

import java.time.Instant;

public interface SessionRevocations {
    default boolean enabled() {
        return false;
    }

    default void replacePrevious(HttpSession session) {}

    default void revoke(HttpSession session) {}

    default boolean allowed(String id, Instant createdAt) {
        return true;
    }

    default boolean allowedForCriticalWrite(String id, Instant createdAt) {
        return true;
    }
}
