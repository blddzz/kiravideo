package io.github.kiravideo.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.kiravideo.infra.database.CriticalWrites;
import io.github.kiravideo.infra.web.CriticalWriteRoutes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.concurrent.atomic.AtomicBoolean;

class SessionAdmissionTest {
    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void onlyExplicitCriticalOperationsUseCriticalAdmission() throws Exception {
        var mvc =
                MockMvcBuilders.standaloneSetup(
                                mock(Class.forName("io.github.kiravideo.upload.UploadController")),
                                mock(Class.forName("io.github.kiravideo.video.VideoController")))
                        .build();
        var context = mvc.getDispatcherServlet().getWebApplicationContext();
        var matches = AccountSecurity.criticalWrites(new CriticalWriteRoutes(context));
        assertThat(matches.matches(new MockHttpServletRequest("POST", "/api/uploads/7/complete")))
                .isTrue();
        assertThat(matches.matches(new MockHttpServletRequest("POST", "/api/videos/7/publish")))
                .isTrue();
        assertThat(matches.matches(new MockHttpServletRequest("POST", "/api/auth/logout")))
                .isTrue();
        for (String path :
                new String[] {
                    "/api/uploads/7/parts/presign",
                    "/api/videos/7/questions",
                    "/api/auth/login",
                    "/api/uploads/7/complete/extra",
                    "/api/uploads/7/complete/"
                }) {
            assertThat(matches.matches(new MockHttpServletRequest("POST", path))).isFalse();
        }
        var store = mock(SessionRevocations.class);
        when(store.allowed(anyString(), any())).thenReturn(true);
        var filter = new SessionValidationFilter(store, matches);
        var request = authenticatedRequest("/api/uploads/7/parts/presign");
        filter.doFilter(request, new MockHttpServletResponse(), (req, response) -> {});
        verify(store).allowed(anyString(), any());
        verify(store, never()).allowedForCriticalWrite(anyString(), any());
    }

    @Test
    void invalidCsrfStopsBeforeRevocationSqlAndCriticalRejectionStopsBeforeTheController()
            throws Exception {
        var store = mock(SessionRevocations.class);
        var validation = new SessionValidationFilter(store, request -> true);
        var csrf = new CsrfFilter(CookieCsrfTokenRepository.withHttpOnlyFalse());
        var response = new MockHttpServletResponse();
        csrf.doFilter(
                authenticatedRequest("/api/uploads/7/complete"),
                response,
                (request, rejected) ->
                        validation.doFilter(request, rejected, (ignored, ignoredResponse) -> {}));
        assertThat(response.getStatus()).isEqualTo(403);
        verifyNoInteractions(store);

        when(store.allowedForCriticalWrite(anyString(), any()))
                .thenThrow(new CriticalWrites.Overloaded());
        var reached = new AtomicBoolean();
        var busy = new MockHttpServletResponse();
        validation.doFilter(
                authenticatedRequest("/api/uploads/7/complete"),
                busy,
                (request, reply) -> reached.set(true));
        assertThat(busy.getStatus()).isEqualTo(503);
        assertThat(reached).isFalse();
    }

    private static MockHttpServletRequest authenticatedRequest(String path) {
        var row = new AccountRow();
        row.id = 1L;
        row.username = "admission_owner";
        row.passwordHash = "unused";
        var user = new AccountUser(row);
        SecurityContextHolder.getContext()
                .setAuthentication(
                        UsernamePasswordAuthenticationToken.authenticated(
                                user, null, user.getAuthorities()));
        var request = new MockHttpServletRequest("POST", path);
        request.setServletPath(path);
        request.setSession(new MockHttpSession());
        return request;
    }
}
