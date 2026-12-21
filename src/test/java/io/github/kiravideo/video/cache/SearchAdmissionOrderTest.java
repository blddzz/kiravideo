package io.github.kiravideo.video.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kiravideo.infra.database.PrimaryReadBudget;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class SearchAdmissionOrderTest {
    @Test
    void waitingForSearchDoesNotEnterTheSharedPrimaryBudget() throws Exception {
        var meters = new SimpleMeterRegistry();
        var primary = new PrimaryReadBudget(meters, 6, 10);
        var guard = new VideoReadLoadGuard(meters, primary);
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 2; i++) {
                threads.submit(
                        () ->
                                guard.search(
                                        "busy",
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
                                            return null;
                                        }));
            }
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> guard.lookup("hot keyword", () -> "SQL"))
                        .isInstanceOfSatisfying(
                                ResponseStatusException.class,
                                error -> assertThat(error.getStatusCode().value()).isEqualTo(503));
                assertThat(meters.find("kiravideo.database.read").timer()).isNull();
                assertThat(meters.get("kiravideo.database.read.active").gauge().value()).isZero();
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void slowSearchesLeaveAllFourHomepageRebuildSlotsAvailable() throws Exception {
        var meters = new SimpleMeterRegistry();
        var guard = new VideoReadLoadGuard(meters, new PrimaryReadBudget(meters, 6, 10));
        var searches = new CountDownLatch(2);
        var rebuilds = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(6)) {
            for (int i = 0; i < 2; i++) {
                threads.submit(() -> guard.catalogLoad("keyword", () -> hold(searches, release)));
            }
            try {
                assertThat(searches.await(2, TimeUnit.SECONDS)).isTrue();
                for (int i = 0; i < 4; i++) {
                    threads.submit(() -> guard.catalogLoad("", () -> hold(rebuilds, release)));
                }
                assertThat(rebuilds.await(2, TimeUnit.SECONDS)).isTrue();
            } finally {
                release.countDown();
            }
        }
    }

    private static Void hold(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("fixture wait expired");
            }
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
