package io.github.kiravideo.account;

import jakarta.servlet.http.HttpSession;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.SessionRepository;
import org.springframework.stereotype.Component;

@Component
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "redis-session", havingValue = "true")
final class SharedSessionViewers implements SessionViewers {
    private final SessionRepository<?> sessions;
    private final SessionRevocations revocations;

    SharedSessionViewers(SessionRepository<?> sessions, SessionRevocations revocations) {
        this.sessions = sessions;
        this.revocations = revocations;
    }

    @Override
    public Viewer watch(HttpSession session) {
        if (session == null) {
            return Viewer.ANONYMOUS;
        }
        String sessionId = session.getId();
        return new Viewer(
                sessionId,
                () -> {
                    var stored = sessions.findById(sessionId);
                    if (stored == null) {
                        return null;
                    }
                    return UserSessionLifecycle.resolveViewerUser(
                            revocations,
                            sessionId,
                            stored.getCreationTime(),
                            stored.getAttribute(
                                    HttpSessionSecurityContextRepository
                                            .SPRING_SECURITY_CONTEXT_KEY));
                });
    }
}
