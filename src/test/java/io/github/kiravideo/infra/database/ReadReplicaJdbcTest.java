package io.github.kiravideo.infra.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

class ReadReplicaJdbcTest {
    @Test
    void returnsQueryResultAndSkipsUnavailableCallbackOnSuccess() {
        var jdbc = mock(JdbcClient.class);
        var replica = new ReadReplicaJdbc(jdbc, () -> 1_000L, () -> {});
        var unavailableCalls = new AtomicInteger();

        var result =
                replica.query(
                        client -> {
                            assertThat(client).isSameAs(jdbc);
                            return "page";
                        },
                        unavailableCalls::incrementAndGet);

        assertThat(result).contains("page");
        assertThat(unavailableCalls.get()).isZero();
    }

    @Test
    void opensThreeSecondCircuitOnDataAccessFailureShortCircuitsAndRecovers() {
        var jdbc = mock(JdbcClient.class);
        var now = new AtomicLong(10_000L);
        var replica = new ReadReplicaJdbc(jdbc, now::get, () -> {});
        var jdbcCalls = new AtomicInteger();
        var unavailableCalls = new AtomicInteger();

        var failed =
                replica.query(
                        client -> {
                            jdbcCalls.incrementAndGet();
                            throw new QueryTimeoutException("replica timeout");
                        },
                        unavailableCalls::incrementAndGet);
        assertThat(failed).isEmpty();
        assertThat(jdbcCalls.get()).isEqualTo(1);
        assertThat(unavailableCalls.get()).isEqualTo(1);

        now.addAndGet(TimeUnit.SECONDS.toNanos(3) - 1);
        var shortCircuited =
                replica.query(
                        client -> {
                            jdbcCalls.incrementAndGet();
                            return "should-not-run";
                        },
                        unavailableCalls::incrementAndGet);
        assertThat(shortCircuited).isEmpty();
        assertThat(jdbcCalls.get()).isEqualTo(1);
        assertThat(unavailableCalls.get()).isEqualTo(1);

        now.addAndGet(1);
        var recovered =
                replica.query(
                        client -> {
                            jdbcCalls.incrementAndGet();
                            return "recovered";
                        },
                        unavailableCalls::incrementAndGet);
        assertThat(recovered).contains("recovered");
        assertThat(jdbcCalls.get()).isEqualTo(2);
        assertThat(unavailableCalls.get()).isEqualTo(1);

        var steady =
                replica.query(
                        client -> {
                            jdbcCalls.incrementAndGet();
                            return "steady";
                        },
                        unavailableCalls::incrementAndGet);
        assertThat(steady).contains("steady");
        assertThat(jdbcCalls.get()).isEqualTo(3);
    }

    @Test
    void failedRecoveryProbeReopensCircuitForAnotherThreeSeconds() {
        var jdbc = mock(JdbcClient.class);
        var now = new AtomicLong(-TimeUnit.SECONDS.toNanos(3));
        var replica = new ReadReplicaJdbc(jdbc, now::get, () -> {});
        var jdbcCalls = new AtomicInteger();
        var unavailableCalls = new AtomicInteger();

        assertThat(
                        replica.query(
                                client -> {
                                    jdbcCalls.incrementAndGet();
                                    throw new QueryTimeoutException("down-1");
                                },
                                unavailableCalls::incrementAndGet))
                .isEmpty();
        assertThat(jdbcCalls.get()).isEqualTo(1);
        assertThat(unavailableCalls.get()).isEqualTo(1);

        // Even when now + 3s wraps through 0, circuit remains open until cooldown elapses.
        now.addAndGet(TimeUnit.SECONDS.toNanos(2));
        assertThat(
                        replica.query(
                                client -> {
                                    jdbcCalls.incrementAndGet();
                                    return "blocked";
                                },
                                unavailableCalls::incrementAndGet))
                .isEmpty();
        assertThat(jdbcCalls.get()).isEqualTo(1);

        // Cooldown elapsed; probe fails again and reopens for another 3s.
        now.addAndGet(TimeUnit.SECONDS.toNanos(2));
        assertThat(
                        replica.query(
                                client -> {
                                    jdbcCalls.incrementAndGet();
                                    throw new QueryTimeoutException("down-2");
                                },
                                unavailableCalls::incrementAndGet))
                .isEmpty();
        assertThat(jdbcCalls.get()).isEqualTo(2);
        assertThat(unavailableCalls.get()).isEqualTo(2);

        now.addAndGet(TimeUnit.SECONDS.toNanos(2));
        assertThat(
                        replica.query(
                                client -> {
                                    jdbcCalls.incrementAndGet();
                                    return "still-blocked";
                                },
                                unavailableCalls::incrementAndGet))
                .isEmpty();
        assertThat(jdbcCalls.get()).isEqualTo(2);
    }

    @Test
    void nonDataAccessExceptionsPropagateWithoutTrippingCircuit() {
        var jdbc = mock(JdbcClient.class);
        var replica = new ReadReplicaJdbc(jdbc, () -> 1_000L, () -> {});
        var unavailableCalls = new AtomicInteger();

        assertThatThrownBy(
                        () ->
                                replica.query(
                                        client -> {
                                            throw new IllegalArgumentException("bad mapper");
                                        },
                                        unavailableCalls::incrementAndGet))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(unavailableCalls.get()).isZero();
        assertThat(replica.query(client -> "still-open")).contains("still-open");
    }

    @Test
    void destroyClosesUnderlyingPoolAndPoolConfigEnforcesReadReplicaLimits() throws Exception {
        var closed = new AtomicBoolean();
        var replica = new ReadReplicaJdbc(mock(JdbcClient.class), () -> 0L, () -> closed.set(true));

        replica.destroy();

        assertThat(closed.get()).isTrue();

        var config =
                ReadReplicaJdbc.poolConfig(
                        "jdbc:mysql://127.0.0.1:3307/kiravideo", "kiravideo_read", "secret");
        assertThat(config.getPoolName()).isEqualTo("public-read-replica");
        assertThat(config.getMaximumPoolSize()).isEqualTo(4);
        assertThat(config.getMinimumIdle()).isZero();
        assertThat(config.isReadOnly()).isTrue();
        assertThat(config.getConnectionTimeout()).isEqualTo(1000L);
        assertThat(config.getValidationTimeout()).isEqualTo(500L);
        assertThat(config.getInitializationFailTimeout()).isEqualTo(-1L);
        assertThat(config.getConnectionInitSql())
                .isEqualTo("SET SESSION max_execution_time = 1000");
        assertThat(config.getDataSourceProperties().getProperty("connectTimeout"))
                .isEqualTo("1000");
        assertThat(config.getDataSourceProperties().getProperty("socketTimeout")).isEqualTo("1000");
    }
}
