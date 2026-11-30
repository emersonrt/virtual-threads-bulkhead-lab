package io.github.emersonrt.lab.concurrency;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;

class ConcurrencyLimiterTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test
    void rejectsAfterWaitingMaxWaitWhenAllSlotsAreTaken() {
        var limiter = new ConcurrencyLimiter("test", 1, Duration.ofMillis(50), registry);
        assertThat(limiter.tryAcquire()).isTrue();

        long start = System.nanoTime();
        assertThat(limiter.tryAcquire()).isFalse();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(50));
        assertThat(limiter.inFlight()).isEqualTo(1);
        assertThat(registry.get("lab.concurrency.rejected").counter().count()).isEqualTo(1);
    }

    @Test
    void aReleasedSlotCanBeTakenAgain() {
        var limiter = new ConcurrencyLimiter("test", 1, Duration.ZERO, registry);

        assertThat(limiter.tryAcquire()).isTrue();
        limiter.release();

        assertThat(limiter.inFlight()).isZero();
        assertThat(limiter.tryAcquire()).isTrue();
    }

    @Test
    void zeroMeansNoLimitButStillCountsInFlight() {
        var limiter = new ConcurrencyLimiter("test", 0, Duration.ZERO, registry);

        for (int i = 0; i < 10_000; i++) {
            assertThat(limiter.tryAcquire()).isTrue();
        }
        assertThat(limiter.inFlight()).isEqualTo(10_000);
    }

    @Test
    void negativeMaxWaitWaitsUntilASlotIsReleased() throws Exception {
        var limiter = new ConcurrencyLimiter("test", 1, Duration.ofMillis(-1), registry);
        assertThat(limiter.tryAcquire()).isTrue();

        var waiter = Thread.ofVirtual().start(limiter::tryAcquire);
        Thread.sleep(100);
        assertThat(waiter.isAlive()).as("still waiting: no deadline").isTrue();

        limiter.release();
        waiter.join(1000);
        assertThat(waiter.isAlive()).isFalse();
        assertThat(registry.get("lab.concurrency.rejected").counter().count()).isZero();
    }
}
