package io.github.kiravideo.infra.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class PrimaryReadBudgetTest {
    @Test
    void rejectsExcessReadsAndReleasesPermitsAfterFailure() throws Exception {
        var meters = new SimpleMeterRegistry();
        var budget = new PrimaryReadBudget(meters, 1, 2);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var threads = Executors.newSingleThreadExecutor()) {
            var first =
                    threads.submit(
                            () ->
                                    budget.read(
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
                assertThatThrownBy(() -> budget.read("session", () -> "unexpected"))
                        .isInstanceOf(PrimaryReadBudget.Overloaded.class);
                assertThat(meters.get("kiravideo.database.read.active").gauge().value())
                        .isEqualTo(1);
                // Existing transactions must not wait for a read permit while owning JDBC/row
                // locks.
                TransactionSynchronizationManager.setActualTransactionActive(true);
                try {
                    assertThat(budget.read("visibility", () -> "writer")).isEqualTo("writer");
                } finally {
                    TransactionSynchronizationManager.clear();
                }
            } finally {
                release.countDown();
            }
            assertThatThrownBy(() -> first.get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IllegalStateException.class);
            assertThat(budget.read("catalog", () -> "recovered")).isEqualTo("recovered");
            assertThat(meters.get("kiravideo.database.read.active").gauge().value()).isZero();
        }
    }

    @Test
    void nestedReadsUseOnePermitAndInvalidBudgetsFailAtStartup() {
        var budget = new PrimaryReadBudget(new SimpleMeterRegistry(), 1, 2);
        assertThat(budget.read("catalog", () -> budget.read("visibility", () -> 7))).isEqualTo(7);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new PrimaryReadBudget(new SimpleMeterRegistry(), 2, 2));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new PrimaryReadBudget(new SimpleMeterRegistry(), 0, 10));
    }
}
