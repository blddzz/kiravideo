package io.github.kiravideo.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.kiravideo.infra.database.CriticalWrites;
import io.github.kiravideo.infra.database.PrimaryReadBudget;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class PrimarySessionRevocationsTest {

    // NIST FIPS 180-4 SHA-256("abc")
    private static final String SHA256_ABC =
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    private static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");

    @Test
    void enforces24HourMaxAgeBoundaryWithoutQueryingDatabaseOnceExpired() {
        var fixture = new Fixture(false);

        assertThat(fixture.revocations.enabled()).isTrue();
        assertThat(
                        fixture.revocations.allowed(
                                "abc", NOW.minus(Duration.ofHours(24).minusSeconds(1))))
                .isTrue();
        verify(fixture.jdbc, times(1)).sql(anyString());

        assertThat(fixture.revocations.allowed("abc", NOW.minus(Duration.ofHours(24)))).isFalse();
        assertThat(
                        fixture.revocations.allowed(
                                "abc", NOW.minus(Duration.ofHours(24).plusSeconds(1))))
                .isFalse();
        assertThat(
                        fixture.revocations.allowedForCriticalWrite(
                                "abc", NOW.minus(Duration.ofHours(24))))
                .isFalse();
        verify(fixture.jdbc, times(1)).sql(anyString());
    }

    @Test
    void enforcesFiveMinuteFutureClockSkewBoundaryWithoutQueryingDatabase() {
        var fixture = new Fixture(false);

        assertThat(fixture.revocations.allowed("abc", NOW.plus(Duration.ofMinutes(5)))).isTrue();
        verify(fixture.jdbc, times(1)).sql(anyString());

        assertThat(
                        fixture.revocations.allowed(
                                "abc", NOW.plus(Duration.ofMinutes(5).plusSeconds(1))))
                .isFalse();
        assertThat(
                        fixture.revocations.allowedForCriticalWrite(
                                "abc", NOW.plus(Duration.ofMinutes(5).plusSeconds(1))))
                .isFalse();
        verify(fixture.jdbc, times(1)).sql(anyString());
    }

    @Test
    void deniesSessionWhenPrimaryTombstoneExistsAndHashesSessionIdWithSha256() {
        var fixture = new Fixture(true);

        assertThat(fixture.revocations.allowed("abc", NOW)).isFalse();
        assertThat(fixture.revocations.allowedForCriticalWrite("abc", NOW)).isFalse();

        var hashCaptor = ArgumentCaptor.forClass(Object.class);
        verify(fixture.statement, times(2)).param(hashCaptor.capture());
        assertThat(hashCaptor.getAllValues()).containsExactly(SHA256_ABC, SHA256_ABC);
    }

    @Test
    void routesOrdinaryAndCriticalAdmissionThroughSeparateBudgets() throws Exception {
        var fixture = new Fixture(false);

        assertThat(fixture.revocations.allowed("abc", NOW)).isTrue();
        assertThat(
                        fixture.meters
                                .get("kiravideo.database.read")
                                .tag("kind", "session")
                                .timer()
                                .count())
                .isEqualTo(1L);
        assertThat(
                        fixture.meters
                                .find("kiravideo.database.critical")
                                .tag("kind", "session-check")
                                .timer())
                .isNull();

        assertThat(fixture.revocations.allowedForCriticalWrite("abc", NOW)).isTrue();
        assertThat(
                        fixture.meters
                                .get("kiravideo.database.read")
                                .tag("kind", "session")
                                .timer()
                                .count())
                .isEqualTo(1L);
        assertThat(
                        fixture.meters
                                .get("kiravideo.database.critical")
                                .tag("kind", "session-check")
                                .timer()
                                .count())
                .isEqualTo(1L);

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var occupant =
                    executor.submit(
                            () ->
                                    fixture.reads.read(
                                            "catalog",
                                            () -> {
                                                entered.countDown();
                                                try {
                                                    release.await(5, TimeUnit.SECONDS);
                                                } catch (InterruptedException interrupted) {
                                                    Thread.currentThread().interrupt();
                                                }
                                                return "busy";
                                            }));
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> fixture.revocations.allowed("abc", NOW))
                        .isInstanceOf(PrimaryReadBudget.Overloaded.class);
                assertThat(fixture.revocations.allowedForCriticalWrite("abc", NOW)).isTrue();
            } finally {
                release.countDown();
            }
            assertThat(occupant.get(2, TimeUnit.SECONDS)).isEqualTo("busy");
        }
    }

    @Test
    void revokeAndReplacePreviousWriteSha256TombstoneAndInvalidatePreviousSession() {
        var fixture = new Fixture(false);
        var first = new MockHttpSession(null, "abc");

        fixture.revocations.revoke(first);
        assertThat(first.isInvalid()).isFalse();
        assertThat(
                        fixture.meters
                                .get("kiravideo.database.critical")
                                .tag("kind", "session-revoke")
                                .timer()
                                .count())
                .isEqualTo(1L);

        var previous = new MockHttpSession(null, "abc");
        fixture.revocations.replacePrevious(previous);
        assertThat(previous.isInvalid()).isTrue();
        assertThat(
                        fixture.meters
                                .get("kiravideo.database.critical")
                                .tag("kind", "session-revoke")
                                .timer()
                                .count())
                .isEqualTo(2L);

        var hashCaptor = ArgumentCaptor.forClass(Object.class);
        verify(fixture.statement, times(2)).param(hashCaptor.capture());
        assertThat(hashCaptor.getAllValues()).containsExactly(SHA256_ABC, SHA256_ABC);
        verify(fixture.statement, times(2)).update();
        verify(fixture.statement, never()).query(Boolean.class);
    }

    private static final class Fixture {
        final JdbcClient jdbc = mock(JdbcClient.class);
        final JdbcClient.StatementSpec statement = mock(JdbcClient.StatementSpec.class);

        @SuppressWarnings("unchecked")
        final JdbcClient.MappedQuerySpec<Boolean> query = mock(JdbcClient.MappedQuerySpec.class);

        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final PrimaryReadBudget reads = new PrimaryReadBudget(meters, 1, 3);
        final CriticalWrites writes =
                new CriticalWrites(mock(PlatformTransactionManager.class), meters, 1, 1, 3);
        final PrimarySessionRevocations revocations =
                new PrimarySessionRevocations(
                        jdbc, reads, writes, Clock.fixed(NOW, ZoneOffset.UTC));

        Fixture(boolean revoked) {
            when(jdbc.sql(anyString())).thenReturn(statement);
            when(statement.param(any())).thenReturn(statement);
            when(statement.query(Boolean.class)).thenReturn(query);
            when(query.single()).thenReturn(revoked);
            when(statement.update()).thenReturn(1);
        }
    }
}
