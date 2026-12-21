package io.github.kiravideo.infra.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class SqlPermitPoolTest {
    @Test
    void acquiresPermitTracksMetricsRejectsExcessAndReleasesAfterFailure() throws Exception {
        var meters = new SimpleMeterRegistry();
        var pool =
                new SqlPermitPool(
                        meters,
                        "kiravideo.database.test",
                        1,
                        () -> new SqlPermitPool.Overloaded("busy"));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var threads = Executors.newSingleThreadExecutor()) {
            var first =
                    threads.submit(
                            () ->
                                    pool.execute(
                                            "catalog",
                                            () -> {
                                                entered.countDown();
                                                try {
                                                    if (!release.await(5, TimeUnit.SECONDS)) {
                                                        throw new IllegalStateException(
                                                                "fixture wait expired");
                                                    }
                                                } catch (InterruptedException interrupted) {
                                                    Thread.currentThread().interrupt();
                                                }
                                                throw new IllegalStateException("SQL failed");
                                            }));
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(meters.get("kiravideo.database.test.active").gauge().value())
                        .isEqualTo(1);
                assertThatThrownBy(() -> pool.execute("detail", () -> "unexpected"))
                        .isInstanceOf(SqlPermitPool.Overloaded.class)
                        .satisfies(
                                error -> {
                                    var overloaded = (SqlPermitPool.Overloaded) error;
                                    assertThat(overloaded.getStatusCode())
                                            .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                                    assertThat(overloaded.getReason()).isEqualTo("busy");
                                });
                assertThat(
                                meters.get("kiravideo.database.test.admission")
                                        .tag("kind", "detail")
                                        .tag("outcome", "rejected")
                                        .counter()
                                        .count())
                        .isEqualTo(1.0);
            } finally {
                release.countDown();
            }
            assertThatThrownBy(() -> first.get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IllegalStateException.class);
            assertThat(pool.execute("catalog", () -> "recovered")).isEqualTo("recovered");
            assertThat(meters.get("kiravideo.database.test.active").gauge().value()).isZero();
            assertThat(meters.get("kiravideo.database.test").tag("kind", "catalog").timer().count())
                    .isEqualTo(2L);
        }
    }

    @Test
    void reentrantSameThreadCallsUseOnePermit() {
        var meters = new SimpleMeterRegistry();
        var pool =
                new SqlPermitPool(
                        meters,
                        "kiravideo.database.test",
                        1,
                        () -> new SqlPermitPool.Overloaded("busy"));

        int value =
                pool.execute(
                        "outer",
                        () -> {
                            assertThat(meters.get("kiravideo.database.test.active").gauge().value())
                                    .isEqualTo(1);
                            return pool.execute("inner", () -> 42);
                        });

        assertThat(value).isEqualTo(42);
        assertThat(meters.get("kiravideo.database.test.active").gauge().value()).isZero();
        assertThat(meters.get("kiravideo.database.test").tag("kind", "outer").timer().count())
                .isEqualTo(1L);
    }

    @Test
    void activeTransactionBypassesExhaustedPool() throws Exception {
        var meters = new SimpleMeterRegistry();
        var pool =
                new SqlPermitPool(
                        meters,
                        "kiravideo.database.test",
                        1,
                        () -> new SqlPermitPool.Overloaded("busy"));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var threads = Executors.newSingleThreadExecutor()) {
            var holder =
                    threads.submit(
                            () ->
                                    pool.execute(
                                            "holder",
                                            () -> {
                                                entered.countDown();
                                                try {
                                                    if (!release.await(5, TimeUnit.SECONDS)) {
                                                        throw new IllegalStateException(
                                                                "fixture wait expired");
                                                    }
                                                } catch (InterruptedException interrupted) {
                                                    Thread.currentThread().interrupt();
                                                }
                                                return "done";
                                            }));
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                TransactionSynchronizationManager.setActualTransactionActive(true);
                try {
                    assertThat(pool.execute("in-tx", () -> "bypassed")).isEqualTo("bypassed");
                } finally {
                    TransactionSynchronizationManager.clear();
                }
            } finally {
                release.countDown();
            }
            assertThat(holder.get(2, TimeUnit.SECONDS)).isEqualTo("done");
        }
    }

    @Test
    void interruptedWaitPreservesInterruptFlagAndRejectsWithoutLeakingPermits() {
        var meters = new SimpleMeterRegistry();
        var pool =
                new SqlPermitPool(
                        meters,
                        "kiravideo.database.test",
                        1,
                        () -> new SqlPermitPool.Overloaded("busy"));
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> pool.execute("interrupted", () -> "unexpected"))
                    .isInstanceOf(SqlPermitPool.Overloaded.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(
                        meters.get("kiravideo.database.test.admission")
                                .tag("kind", "interrupted")
                                .tag("outcome", "rejected")
                                .counter()
                                .count())
                .isEqualTo(1.0);
        assertThat(meters.get("kiravideo.database.test.active").gauge().value()).isZero();
        assertThat(pool.execute("after-interrupt", () -> "ok")).isEqualTo("ok");
    }

    @Test
    void validatesCombinedAndSinglePoolBudgets() {
        assertThatCode(() -> SqlPermitPool.validateBudgets(6, 2, 10)).doesNotThrowAnyException();
        assertThatCode(() -> SqlPermitPool.validateBudgets(1, 1, 3)).doesNotThrowAnyException();
        assertThatIllegalArgumentException()
                .isThrownBy(() -> SqlPermitPool.validateBudgets(0, 2, 10));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> SqlPermitPool.validateBudgets(6, 0, 10));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> SqlPermitPool.validateBudgets(6, 2, 8));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> SqlPermitPool.validateBudgets(6, 3, 8));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> SqlPermitPool.validateBudgets(Integer.MAX_VALUE, 1, 10));

        assertThatCode(() -> SqlPermitPool.validateBudget(1, 2)).doesNotThrowAnyException();
        assertThatIllegalArgumentException().isThrownBy(() -> SqlPermitPool.validateBudget(0, 10));
        assertThatIllegalArgumentException().isThrownBy(() -> SqlPermitPool.validateBudget(2, 2));
        assertThatIllegalArgumentException().isThrownBy(() -> SqlPermitPool.validateBudget(3, 2));
    }

    @Test
    void primaryReadAndCriticalWriteOverloadedExtendSharedOverloadedWithPreservedMessages() {
        var readOverloaded = new PrimaryReadBudget.Overloaded();
        var criticalOverloaded = new CriticalWrites.Overloaded();

        assertThat(readOverloaded).isInstanceOf(SqlPermitPool.Overloaded.class);
        assertThat(readOverloaded.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(readOverloaded.getReason()).isEqualTo("数据库读取繁忙，请稍后重试");

        assertThat(criticalOverloaded).isInstanceOf(SqlPermitPool.Overloaded.class);
        assertThat(criticalOverloaded.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(criticalOverloaded.getReason()).isEqualTo("写入服务繁忙，请稍后重试");
    }
}
