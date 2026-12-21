package io.github.kiravideo.account;

import io.github.kiravideo.infra.database.CriticalWrites;
import io.github.kiravideo.infra.database.PrimaryReads;

import jakarta.servlet.http.HttpSession;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.function.Supplier;

/** Primary-DB tombstones prevent a lagging Redis failover from resurrecting a logged-out session. */
@Component
@Profile("!worker")
@ConditionalOnProperty(
        prefix = "kiravideo.features",
        name = "session-revocations",
        havingValue = "true")
class PrimarySessionRevocations implements SessionRevocations {
    private final JdbcClient jdbc;
    private final PrimaryReads reads;
    private final CriticalWrites writes;
    private final Clock clock;

    @Autowired
    PrimarySessionRevocations(JdbcClient jdbc, PrimaryReads reads, CriticalWrites writes) {
        this(jdbc, reads, writes, Clock.systemUTC());
    }

    PrimarySessionRevocations(
            JdbcClient jdbc, PrimaryReads reads, CriticalWrites writes, Clock clock) {
        this.jdbc = jdbc;
        this.reads = reads;
        this.writes = writes;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public void replacePrevious(HttpSession session) {
        revoke(session);
        session.invalidate();
    }

    @Override
    public void revoke(HttpSession session) {
        writes.execute(
                "session-revoke",
                () ->
                        jdbc.sql(
                                        """
                INSERT INTO session_revocations (session_hash, expires_at)
                VALUES (?, TIMESTAMPADD(HOUR, 48, CURRENT_TIMESTAMP(6)))
                ON DUPLICATE KEY UPDATE expires_at = TIMESTAMPADD(HOUR, 48, CURRENT_TIMESTAMP(6))
                """)
                                .param(hash(session.getId()))
                                .update());
    }

    @Override
    public boolean allowed(String id, Instant createdAt) {
        return allowed(id, createdAt, false);
    }

    /** Only allowlisted critical operations use the bounded critical SQL budget. */
    @Override
    public boolean allowedForCriticalWrite(String id, Instant createdAt) {
        return allowed(id, createdAt, true);
    }

    private boolean allowed(String id, Instant createdAt, boolean critical) {
        var age = Duration.between(createdAt, Instant.now(clock));
        if (age.isNegative() && age.abs().compareTo(Duration.ofMinutes(5)) > 0) {
            return false;
        }
        if (age.compareTo(Duration.ofHours(24)) >= 0) {
            return false;
        }
        Supplier<Boolean> check =
                () ->
                        !jdbc.sql(
                                        """
                SELECT EXISTS(SELECT 1 FROM session_revocations
                    WHERE session_hash = ? AND expires_at > CURRENT_TIMESTAMP(6))
                """)
                                .param(hash(id))
                                .query(Boolean.class)
                                .single();
        return critical ? writes.execute("session-check", check) : reads.read("session", check);
    }

    @Scheduled(fixedDelay = 60000)
    public void cleanExpired() {
        jdbc.sql(
                        "DELETE FROM session_revocations WHERE expires_at <= CURRENT_TIMESTAMP(6) LIMIT 1000")
                .update();
    }

    private static String hash(String id) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(id.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
