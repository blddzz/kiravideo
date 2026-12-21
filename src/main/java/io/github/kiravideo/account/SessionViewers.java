package io.github.kiravideo.account;

import jakarta.servlet.http.HttpSession;

import org.springframework.security.core.context.SecurityContext;

import java.util.function.Supplier;

/** Capture a request's session reference and resolve its current identity during a later SSE check. */
public interface SessionViewers {
    Viewer watch(HttpSession session);

    static Long userId(Object securityContext) {
        return securityContext instanceof SecurityContext context
                ? AccountIdentity.userId(context.getAuthentication())
                : null;
    }

    record Viewer(String sessionId, Supplier<Long> load) {
        public static final Viewer ANONYMOUS = new Viewer(null, () -> null);
    }
}
