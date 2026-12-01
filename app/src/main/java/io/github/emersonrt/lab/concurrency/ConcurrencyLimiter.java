package io.github.emersonrt.lab.concurrency;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Caps how many requests the service processes at the same time: the inbound limit.
 *
 * <p>A caller over the limit waits up to {@code maxWait} for a free slot and is then rejected. The
 * wait is bounded on purpose: without a deadline the queue grows past the client's timeout, and the
 * service spends its capacity on requests nobody is waiting for (measured under sustained overload:
 * 253 vs 50 responses/s over a 100 s run, with the same CPU).
 *
 * <p>Hand-rolled because it has to run before Spring MVC (on Tomcat's executor, or in a servlet
 * filter). Annotations such as {@code @ConcurrencyLimit} run on a bean method, after the request
 * has been read and parsed.
 *
 * <p>{@code maxConcurrent <= 0} means "no limit". The limiter still counts requests in flight, so
 * the unlimited variants expose the same metrics.
 */
public final class ConcurrencyLimiter {

    private final int maxConcurrent;
    private final Semaphore permits;
    private final long maxWaitNanos;
    private final Counter rejected;

    public ConcurrencyLimiter(String name, int maxConcurrent, Duration maxWait, MeterRegistry registry) {
        this.maxConcurrent = maxConcurrent > 0 ? maxConcurrent : Integer.MAX_VALUE;
        // Fair: callers that wait are served in arrival order, so no request starves.
        this.permits = new Semaphore(this.maxConcurrent, true);
        this.maxWaitNanos = maxWait.toNanos();

        Gauge.builder("lab.concurrency.in_flight", this, ConcurrencyLimiter::inFlight)
                .tag("limiter", name)
                .description("Requests currently holding a slot")
                .register(registry);
        Gauge.builder("lab.concurrency.waiting", permits, Semaphore::getQueueLength)
                .tag("limiter", name)
                .description("Requests waiting for a slot (estimate)")
                .register(registry);
        this.rejected = Counter.builder("lab.concurrency.rejected")
                .tag("limiter", name)
                .description("Requests rejected after waiting maxWait")
                .register(registry);
    }

    /**
     * Takes a slot, waiting at most {@code maxWait}. Every {@code true} must be paired with
     * {@link #release()}. Waiting parks a virtual thread; it does not hold a carrier thread.
     *
     * <p>A negative {@code maxWait} waits as long as it takes and never rejects: the reference
     * POC's behavior, kept so both designs can be measured with the same metrics.
     */
    public boolean tryAcquire() {
        if (maxWaitNanos < 0) {
            permits.acquireUninterruptibly();
            return true;
        }
        try {
            if (permits.tryAcquire(maxWaitNanos, TimeUnit.NANOSECONDS)) {
                return true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        rejected.increment();
        return false;
    }

    public void release() {
        permits.release();
    }

    public int inFlight() {
        return maxConcurrent - permits.availablePermits();
    }
}
