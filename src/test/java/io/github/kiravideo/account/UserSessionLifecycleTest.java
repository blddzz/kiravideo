package io.github.kiravideo.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.kiravideo.infra.database.CriticalWrites;
import io.github.kiravideo.infra.database.PrimaryReadBudget;
import io.github.kiravideo.infra.database.SqlPermitPool;

import jakarta.servlet.http.HttpSession;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.session.MapSession;
import org.springframework.session.SessionRepository;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

class UserSessionLifecycleTest {

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void localSessionViewersEnforcesSessionRevocationsAndHandlesInvalidationAndTransientErrors() {
        var revocations = mock(SessionRevocations.class);
        var viewers = new AccountFeatureDefaults().localSessionViewers(revocations);

        assertThat(viewers.watch(null)).isEqualTo(SessionViewers.Viewer.ANONYMOUS);

        var session = authenticatedSession("local-sess-1", 42L, "alice");
        var createdAt = Instant.ofEpochMilli(session.getCreationTime());

        when(revocations.allowed("local-sess-1", createdAt)).thenReturn(true);
        var viewer = viewers.watch(session);
        assertThat(viewer.sessionId()).isEqualTo("local-sess-1");
        assertThat(viewer.load().get()).isEqualTo(42L);
        verify(revocations).allowed("local-sess-1", createdAt);

        when(revocations.allowed("local-sess-1", createdAt)).thenReturn(false);
        assertThat(viewer.load().get()).isNull();

        doThrow(new DataAccessResourceFailureException("db down"))
                .when(revocations)
                .allowed("local-sess-1", createdAt);
        assertThatThrownBy(() -> viewer.load().get())
                .isInstanceOf(DataAccessResourceFailureException.class);

        doThrow(new PrimaryReadBudget.Overloaded())
                .when(revocations)
                .allowed("local-sess-1", createdAt);
        assertThatThrownBy(() -> viewer.load().get())
                .isInstanceOf(PrimaryReadBudget.Overloaded.class);

        session.invalidate();
        assertThat(viewer.load().get()).isNull();

        var anonymousSession = new MockHttpSession(null, "anon-sess");
        var revocationsUnused = mock(SessionRevocations.class);
        var anonViewer =
                new AccountFeatureDefaults()
                        .localSessionViewers(revocationsUnused)
                        .watch(anonymousSession);
        assertThat(anonViewer.load().get()).isNull();
        verifyNoInteractions(revocationsUnused);
    }

    @Test
    void watchLocalViewerAndSharedSessionViewersShareRevocationEnforcement() {
        var fixture = new LifecycleFixture();
        var local = authenticatedSession("local-sess-2", 7L, "bob");
        var createdAt = Instant.ofEpochMilli(local.getCreationTime());
        when(fixture.revocations.allowed("local-sess-2", createdAt)).thenReturn(true, false);

        var localViewer = fixture.lifecycle.watchLocalViewer(local);
        assertThat(localViewer.load().get()).isEqualTo(7L);
        assertThat(localViewer.load().get()).isNull();
        assertThat(fixture.lifecycle.watchLocalViewer(null))
                .isEqualTo(SessionViewers.Viewer.ANONYMOUS);

        @SuppressWarnings("unchecked")
        SessionRepository<MapSession> repository = mock(SessionRepository.class);
        var sharedViewers = new SharedSessionViewers(repository, fixture.revocations);
        var stored = new MapSession("shared-sess-1");
        stored.setCreationTime(Instant.parse("2026-06-01T10:00:00Z"));
        stored.setAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(authentication(99L, "carol")));

        when(repository.findById("shared-sess-1")).thenReturn(stored);
        when(fixture.revocations.allowed("shared-sess-1", stored.getCreationTime()))
                .thenReturn(true, false);

        var sharedViewer = sharedViewers.watch(new MockHttpSession(null, "shared-sess-1"));
        assertThat(sharedViewer.load().get()).isEqualTo(99L);
        assertThat(sharedViewer.load().get()).isNull();

        when(repository.findById("shared-sess-1")).thenReturn(null);
        assertThat(sharedViewer.load().get()).isNull();
    }

    @Test
    void loginAuthenticatesReplacesPreviousSessionRotatesAndSavesContextInOrder() {
        var fixture = new LifecycleFixture();
        var auth = authentication(42L, "alice");
        when(fixture.authenticationManager.authenticate(any())).thenReturn(auth);

        var request = new MockHttpServletRequest("POST", "/api/auth/login");
        var previous = new MockHttpSession(null, "old-session");
        request.setSession(previous);
        var response = new MockHttpServletResponse();

        var view = fixture.lifecycle.login("alice", "valid-password", request, response);

        assertThat(view).isEqualTo(new AccountService.AccountView(42L, "alice"));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(auth);

        var order =
                inOrder(
                        fixture.authenticationManager,
                        fixture.revocations,
                        fixture.sessionStrategy,
                        fixture.securityContextRepository);
        order.verify(fixture.authenticationManager).authenticate(any());
        order.verify(fixture.revocations).replacePrevious(previous);
        order.verify(fixture.sessionStrategy).onAuthentication(auth, request, response);
        order.verify(fixture.securityContextRepository)
                .saveContext(any(), eq(request), eq(response));
    }

    @Test
    void loginWithoutExistingSessionSkipsReplacePreviousAndSavesContext() {
        var fixture = new LifecycleFixture();
        var auth = authentication(11L, "dave");
        when(fixture.authenticationManager.authenticate(any())).thenReturn(auth);

        var request = new MockHttpServletRequest("POST", "/api/auth/login");
        var response = new MockHttpServletResponse();

        var view = fixture.lifecycle.login("dave", "valid-password", request, response);

        assertThat(view).isEqualTo(new AccountService.AccountView(11L, "dave"));
        verify(fixture.revocations, never()).replacePrevious(any());
        verify(fixture.sessionStrategy).onAuthentication(auth, request, response);
        verify(fixture.securityContextRepository).saveContext(any(), eq(request), eq(response));
    }

    @Test
    void loginRejectsInvalidCredentialsAndAuthenticationErrorsWithoutSessionMutation() {
        var fixture = new LifecycleFixture();
        var request = new MockHttpServletRequest("POST", "/api/auth/login");
        request.setSession(new MockHttpSession(null, "existing"));
        var response = new MockHttpServletResponse();

        assertThatThrownBy(() -> fixture.lifecycle.login("a", "short", request, response))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(
                        ex ->
                                assertThat(((ResponseStatusException) ex).getStatusCode())
                                        .isEqualTo(HttpStatus.BAD_REQUEST));
        verifyNoInteractions(
                fixture.authenticationManager,
                fixture.revocations,
                fixture.sessionStrategy,
                fixture.securityContextRepository);

        when(fixture.authenticationManager.authenticate(any()))
                .thenThrow(new BadCredentialsException("bad"));
        assertThatThrownBy(
                        () -> fixture.lifecycle.login("alice", "wrong-password", request, response))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(
                        ex -> {
                            var rse = (ResponseStatusException) ex;
                            assertThat(rse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
                            assertThat(rse.getReason()).isEqualTo("用户名或密码错误");
                        });
        verifyNoInteractions(
                fixture.revocations, fixture.sessionStrategy, fixture.securityContextRepository);
    }

    @Test
    void logoutRevokesCurrentSessionAndIgnoresAbsentSession() {
        var fixture = new LifecycleFixture();
        var noSession = new MockHttpServletRequest("POST", "/api/auth/logout");
        fixture.lifecycle.logout(noSession);
        verifyNoInteractions(fixture.revocations);

        var withSession = new MockHttpServletRequest("POST", "/api/auth/logout");
        var session = new MockHttpSession(null, "active-session");
        withSession.setSession(session);
        fixture.lifecycle.logout(withSession);
        verify(fixture.revocations).revoke(session);
    }

    @Test
    void validateRequestRoutesAdmissionTiersAndSafelyClearsDisallowedSessions() {
        var fixture = new LifecycleFixture();

        // Anonymous request: no-op
        var anonRequest = new MockHttpServletRequest("GET", "/api/videos");
        fixture.lifecycle.validateRequest(anonRequest, request -> false);
        verifyNoInteractions(fixture.revocations);

        // Authenticated request without session: clears context
        SecurityContextHolder.getContext().setAuthentication(authentication(5L, "erin"));
        var missingSession = new MockHttpServletRequest("GET", "/api/me/videos");
        fixture.lifecycle.validateRequest(missingSession, request -> false);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

        // Ordinary request allowed
        var ordinarySession = new MockHttpSession(null, "ord-1");
        var ordCreatedAt = Instant.ofEpochMilli(ordinarySession.getCreationTime());
        when(fixture.revocations.allowed("ord-1", ordCreatedAt)).thenReturn(true);
        SecurityContextHolder.getContext().setAuthentication(authentication(5L, "erin"));
        var ordRequest = new MockHttpServletRequest("GET", "/api/me/videos");
        ordRequest.setSession(ordinarySession);
        fixture.lifecycle.validateRequest(ordRequest, request -> false);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        assertThat(ordinarySession.isInvalid()).isFalse();
        verify(fixture.revocations).allowed("ord-1", ordCreatedAt);
        verify(fixture.revocations, never()).allowedForCriticalWrite(any(), any());

        // Critical write disallowed -> clears context and invalidates session
        var criticalSession = new MockHttpSession(null, "crit-1");
        var critCreatedAt = Instant.ofEpochMilli(criticalSession.getCreationTime());
        when(fixture.revocations.allowedForCriticalWrite("crit-1", critCreatedAt))
                .thenReturn(false);
        SecurityContextHolder.getContext().setAuthentication(authentication(5L, "erin"));
        var critRequest = new MockHttpServletRequest("POST", "/api/videos/7/publish");
        critRequest.setSession(criticalSession);
        fixture.lifecycle.validateRequest(critRequest, request -> true);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(criticalSession.isInvalid()).isTrue();

        // Disallowed session whose invalidate() throws DataAccessException -> tolerated
        HttpSession failingSession = mock(HttpSession.class);
        when(failingSession.getId()).thenReturn("redis-down-sess");
        when(failingSession.getCreationTime()).thenReturn(1_700_000_000_000L);
        doThrow(new DataAccessResourceFailureException("redis down"))
                .when(failingSession)
                .invalidate();
        when(fixture.revocations.allowed(
                        "redis-down-sess", Instant.ofEpochMilli(1_700_000_000_000L)))
                .thenReturn(false);
        SecurityContextHolder.getContext().setAuthentication(authentication(5L, "erin"));
        var failingRequest = new MockHttpServletRequest("GET", "/api/me/videos");
        failingRequest.setSession(failingSession);
        fixture.lifecycle.validateRequest(failingRequest, request -> false);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(failingSession).invalidate();
    }

    @Test
    void sessionValidationFilterReturns503WithChineseMessageOnOverloadOrDatabaseFailure()
            throws Exception {
        var fixture = new LifecycleFixture();
        RequestMatcher matcher = mock(RequestMatcher.class);
        var filter = new SessionValidationFilter(fixture.lifecycle, matcher);

        // Anonymous request skips critical matcher and revocations
        var anonReached = new AtomicBoolean();
        filter.doFilter(
                new MockHttpServletRequest("GET", "/api/videos"),
                new MockHttpServletResponse(),
                (req, res) -> anonReached.set(true));
        assertThat(anonReached).isTrue();
        verifyNoInteractions(matcher, fixture.revocations);

        when(matcher.matches(any())).thenReturn(false);
        for (RuntimeException failure :
                new RuntimeException[] {
                    new DataAccessResourceFailureException("db down"),
                    new PrimaryReadBudget.Overloaded(),
                    new CriticalWrites.Overloaded(),
                    new SqlPermitPool.Overloaded("pool busy")
                }) {
            SecurityContextHolder.getContext().setAuthentication(authentication(8L, "frank"));
            var request = new MockHttpServletRequest("GET", "/api/me/videos");
            request.setSession(new MockHttpSession(null, "sess-fail"));
            doThrow(failure).when(fixture.revocations).allowed(any(), any());

            var response = new MockHttpServletResponse();
            var reached = new AtomicBoolean();
            filter.doFilter(request, response, (req, res) -> reached.set(true));

            assertThat(response.getStatus()).isEqualTo(503);
            assertThat(response.getErrorMessage()).isEqualTo("身份服务暂不可用");
            assertThat(reached).isFalse();
        }
    }

    @Test
    void accountControllerDelegatesLoginToUserSessionLifecycle() throws Exception {
        var accounts = mock(AccountService.class);
        var lifecycle = mock(UserSessionLifecycle.class);
        var mvc =
                MockMvcBuilders.standaloneSetup(new AccountController(accounts, lifecycle)).build();

        when(lifecycle.login(eq("alice"), eq("secret-pass"), any(), any()))
                .thenReturn(new AccountService.AccountView(42L, "alice"));

        mvc.perform(
                        MockMvcRequestBuilders.post("/api/auth/login")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"username\":\"alice\",\"password\":\"secret-pass\"}"))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.id").value(42))
                .andExpect(MockMvcResultMatchers.jsonPath("$.username").value("alice"));

        verify(lifecycle).login(eq("alice"), eq("secret-pass"), any(), any());
    }

    private static MockHttpSession authenticatedSession(String id, long userId, String username) {
        var session = new MockHttpSession(null, id);
        session.setAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(authentication(userId, username)));
        return session;
    }

    private static Authentication authentication(long userId, String username) {
        var row = new AccountRow();
        row.id = userId;
        row.username = username;
        row.passwordHash = "unused";
        var user = new AccountUser(row);
        return UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
    }

    private static final class LifecycleFixture {
        final AuthenticationManager authenticationManager = mock(AuthenticationManager.class);
        final SessionAuthenticationStrategy sessionStrategy =
                mock(SessionAuthenticationStrategy.class);
        final SecurityContextRepository securityContextRepository =
                mock(SecurityContextRepository.class);
        final SessionRevocations revocations = mock(SessionRevocations.class);
        final UserSessionLifecycle lifecycle =
                new UserSessionLifecycle(
                        authenticationManager,
                        sessionStrategy,
                        securityContextRepository,
                        revocations);
    }
}
