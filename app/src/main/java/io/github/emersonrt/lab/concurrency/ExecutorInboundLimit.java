package io.github.emersonrt.lab.concurrency;

import java.io.IOException;
import java.util.concurrent.Executor;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.apache.tomcat.util.threads.VirtualThreadExecutor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.tomcat.ConfigurableTomcatWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The inbound limit (default mode): a semaphore around Tomcat's virtual thread executor, with a
 * deadline. Based on the reference POC (github.com/simaoramos/poc-virtual-threads-webflux), plus
 * the deadline it did not have.
 *
 * <p>A request over the limit waits on a parked virtual thread before Tomcat parses it. Measured:
 * ~18 KB of heap per waiting request here, against ~105 KB when the same request waits in a servlet
 * filter (see ADR 0001).
 *
 * <p>The semaphore wraps each task Tomcat hands to the executor. With HTTP/1.1 that is one request
 * per task, so the limit counts requests in progress.
 *
 * <p>Before the task runs there is no HTTP request to answer. So when the deadline passes, the task
 * runs with a mark on the thread, Tomcat parses the request, and a minimal filter answers 503.
 * Tomcat processes the request on the thread that runs the task, so the mark reaches the filter.
 * {@code max-wait < 0} waits forever instead (the reference POC's behavior, for comparison only).
 */
@Configuration
@ConditionalOnProperty(name = "lab.inbound-limit.mode", havingValue = "executor", matchIfMissing = true)
class ExecutorInboundLimit {

    private static final ThreadLocal<Boolean> OVER_LIMIT = new ThreadLocal<>();

    @Bean
    WebServerFactoryCustomizer<ConfigurableTomcatWebServerFactory> executorLimitCustomizer(ConcurrencyLimiter inboundLimiter) {
        return new LimitCustomizer(inboundLimiter);
    }

    @Bean
    FilterRegistrationBean<RejectOverLimitFilter> rejectOverLimitFilter() {
        var registration = new FilterRegistrationBean<>(new RejectOverLimitFilter());
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    /** Runs after the Boot customizer that installs the virtual thread executor. */
    private record LimitCustomizer(ConcurrencyLimiter limiter)
            implements WebServerFactoryCustomizer<ConfigurableTomcatWebServerFactory>, Ordered {

        @Override
        public void customize(ConfigurableTomcatWebServerFactory factory) {
            factory.addProtocolHandlerCustomizers(handler -> {
                if (handler.getExecutor() instanceof VirtualThreadExecutor virtual) {
                    handler.setExecutor(new LimitedExecutor(virtual, limiter));
                }
            });
        }

        @Override
        public int getOrder() {
            return Ordered.LOWEST_PRECEDENCE;
        }
    }

    private record LimitedExecutor(Executor delegate, ConcurrencyLimiter limiter) implements Executor {

        @Override
        public void execute(Runnable task) {
            delegate.execute(() -> {
                if (!limiter.tryAcquire()) {
                    OVER_LIMIT.set(Boolean.TRUE); // no slot: let Tomcat parse it only to answer 503
                    try {
                        task.run();
                    } finally {
                        OVER_LIMIT.remove();
                    }
                    return;
                }
                try {
                    task.run();
                } finally {
                    limiter.release();
                }
            });
        }
    }

    static class RejectOverLimitFilter extends OncePerRequestFilter {

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            if (Boolean.TRUE.equals(OVER_LIMIT.get())) {
                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                response.setHeader("Retry-After", "1");
                return;
            }
            chain.doFilter(request, response);
        }
    }
}
