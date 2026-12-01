package io.github.emersonrt.lab.concurrency.comparison;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import io.github.emersonrt.lab.concurrency.ConcurrencyLimiter;

import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Comparison only. Inbound limit in a servlet filter, the alternative to the chosen design
 * ({@code ExecutorInboundLimit}, on Tomcat's executor). Loaded only with
 * {@code lab.inbound-limit.mode=filter}. Two uses in the benchmark: the filter variants, and, with
 * the limit off, counting requests in flight for the {@code platform} and {@code virtual} baselines
 * (on platform threads there is no virtual thread executor to hook).
 *
 * <p>With platform threads, {@code server.tomcat.threads.max} (200) did two jobs: it ran requests
 * and it capped how many ran at once. Virtual threads keep the first job and drop the second, so
 * under a spike every request enters at once and each one holds buffers, a stack and its objects on
 * the heap. This filter puts the cap back.
 *
 * <p>It runs before Spring MVC, JSON parsing and any business code, so a rejected request costs a
 * short wait, header parsing and a 503 with {@code Retry-After}. But the request waits after Tomcat
 * has parsed it, which costs more heap per waiting request than the executor (measured ~105 KB vs
 * ~18 KB). With a short deadline the queue is small and both performed the same (see ADR 0001).
 */
public class InboundConcurrencyLimitFilter extends OncePerRequestFilter {

    private final ConcurrencyLimiter limiter;

    public InboundConcurrencyLimitFilter(ConcurrencyLimiter limiter) {
        this.limiter = limiter;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!limiter.tryAcquire()) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            response.setHeader("Retry-After", "1");
            return;
        }
        try {
            chain.doFilter(request, response);
        } finally {
            limiter.release();
        }
    }
}
