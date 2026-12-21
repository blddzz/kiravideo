package io.github.kiravideo.account;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;

/**
 * Coordinates user session lifecycle transitions: login rotation, logout revocation, HTTP request
 * admission validation, and SSE viewer revocation checks.
 */
@Component
@Profile("!worker")
class UserSessionLifecycle {

    private final AuthenticationManager authenticationManager;
    private final SessionAuthenticationStrategy sessionStrategy;
    private final SecurityContextRepository securityContextRepository;
    private final SessionRevocations revocations;

    UserSessionLifecycle(
            AuthenticationManager authenticationManager,
            SessionAuthenticationStrategy sessionStrategy,
            SecurityContextRepository securityContextRepository,
            SessionRevocations revocations) {
        this.authenticationManager = authenticationManager;
        this.sessionStrategy = sessionStrategy;
        this.securityContextRepository = securityContextRepository;
        this.revocations = revocations;
    }

    boolean revocationsEnabled() {
        return revocations.enabled();
    }

    AccountService.AccountView login(
            String username,
            String password,
            HttpServletRequest request,
            HttpServletResponse response) {
        AccountService.validateCredentials(username, password);
        var token = UsernamePasswordAuthenticationToken.unauthenticated(username, password);
        Authentication authentication;
        try {
            authentication = authenticationManager.authenticate(token);
            var previous = request.getSession(false);
            if (previous != null) {
                revocations.replacePrevious(previous);
            }
            sessionStrategy.onAuthentication(authentication, request, response);
        } catch (AuthenticationException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        }
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        securityContextRepository.saveContext(context, request, response);
        return new AccountService.AccountView(
                AccountIdentity.requireUserId(authentication), authentication.getName());
    }

    void logout(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session != null) {
            revocations.revoke(session);
        }
    }

    void validateRequest(HttpServletRequest request, RequestMatcher criticalWrites) {
        validateRequest(request, criticalWrites, revocations);
    }

    SessionViewers.Viewer watchLocalViewer(HttpSession session) {
        return watchLocalViewer(session, revocations);
    }

    static void validateRequest(
            HttpServletRequest request,
            RequestMatcher criticalWrites,
            SessionRevocations revocations) {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof AccountUser)) {
            return;
        }
        var session = request.getSession(false);
        boolean allowed = false;
        if (session != null) {
            String sessionId = null;
            Instant createdAt = null;
            try {
                sessionId = session.getId();
                createdAt = Instant.ofEpochMilli(session.getCreationTime());
            } catch (IllegalStateException invalidated) {
                // Already invalidated concurrently; treat as disallowed and clear security context.
            }
            if (sessionId != null && createdAt != null) {
                allowed =
                        criticalWrites.matches(request)
                                ? revocations.allowedForCriticalWrite(sessionId, createdAt)
                                : revocations.allowed(sessionId, createdAt);
            }
        }
        if (!allowed) {
            SecurityContextHolder.clearContext();
            if (session != null) {
                try {
                    session.invalidate();
                } catch (DataAccessException | IllegalStateException unavailable) {
                    /* the primary tombstone/absolute age still denies this ID */
                }
            }
        }
    }

    static SessionViewers.Viewer watchLocalViewer(
            HttpSession session, SessionRevocations revocations) {
        if (session == null) {
            return SessionViewers.Viewer.ANONYMOUS;
        }
        String sessionId = session.getId();
        return new SessionViewers.Viewer(
                sessionId,
                () -> {
                    Object securityContext;
                    Instant createdAt;
                    try {
                        securityContext =
                                session.getAttribute(
                                        HttpSessionSecurityContextRepository
                                                .SPRING_SECURITY_CONTEXT_KEY);
                        createdAt = Instant.ofEpochMilli(session.getCreationTime());
                    } catch (IllegalStateException invalidated) {
                        return null;
                    }
                    return resolveViewerUser(revocations, sessionId, createdAt, securityContext);
                });
    }

    static Long resolveViewerUser(
            SessionRevocations revocations,
            String sessionId,
            Instant createdAt,
            Object securityContext) {
        Long user = SessionViewers.userId(securityContext);
        return user != null && revocations.allowed(sessionId, createdAt) ? user : null;
    }
}
