package io.github.kiravideo.infra.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class CriticalWritesTest {
    @Test
    void admitsBeforeStartingTransactionAndReleasesAfterCommit() throws Exception {
        var manager = mock(PlatformTransactionManager.class);
        var meters = new SimpleMeterRegistry();
        var writes = new CriticalWrites(manager, meters, 1, 1, 3);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var threads = Executors.newSingleThreadExecutor()) {
            var first =
                    threads.submit(
                            () ->
                                    writes.execute(
                                            "fixture",
                                            () -> {
                                                entered.countDown();
                                                try {
                                                    if (!release.await(5, TimeUnit.SECONDS)) {
                                                        throw new AssertionError(
                                                                "fixture wait expired");
                                                    }
                                                } catch (InterruptedException interrupted) {
                                                    Thread.currentThread().interrupt();
                                                }
                                                return 1;
                                            }));
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> writes.transaction("fixture", () -> "unexpected"))
                        .isInstanceOf(CriticalWrites.Overloaded.class);
                verifyNoInteractions(manager);
            } finally {
                release.countDown();
            }
            assertThat(first.get(2, TimeUnit.SECONDS)).isEqualTo(1);
        }
        when(manager.getTransaction(any()))
                .thenAnswer(
                        ignored -> {
                            assertThat(
                                            meters.get("kiravideo.database.critical.active")
                                                    .gauge()
                                                    .value())
                                    .isEqualTo(1);
                            return new SimpleTransactionStatus();
                        });
        doAnswer(
                        ignored -> {
                            assertThat(
                                            meters.get("kiravideo.database.critical.active")
                                                    .gauge()
                                                    .value())
                                    .isEqualTo(1);
                            return null;
                        })
                .when(manager)
                .commit(any());
        assertThat(writes.transaction("fixture", () -> writes.execute("nested", () -> "ok")))
                .isEqualTo("ok");
        assertThat(meters.get("kiravideo.database.critical.active").gauge().value()).isZero();
        assertThatThrownBy(() -> new CriticalWrites(manager, meters, 2, 6, 8))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
