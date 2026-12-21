package io.github.kiravideo.account;

import io.github.kiravideo.infra.database.SqlPermitPool;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.dao.DataAccessException;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.function.Consumer;

final class SessionValidationFilter extends OncePerRequestFilter {
    private final Consumer<HttpServletRequest> validator;

    SessionValidationFilter(UserSessionLifecycle sessions, RequestMatcher criticalWrites) {
        this(request -> sessions.validateRequest(request, criticalWrites));
    }

    SessionValidationFilter(SessionRevocations revocations, RequestMatcher criticalWrites) {
        this(request -> UserSessionLifecycle.validateRequest(request, criticalWrites, revocations));
    }

    private SessionValidationFilter(Consumer<HttpServletRequest> validator) {
        this.validator = validator;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            validator.accept(request);
            chain.doFilter(request, response);
        } catch (DataAccessException | SqlPermitPool.Overloaded unavailable) {
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "身份服务暂不可用");
        }
    }
}
