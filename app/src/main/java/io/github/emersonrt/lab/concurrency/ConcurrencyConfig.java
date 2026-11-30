package io.github.emersonrt.lab.concurrency;

import java.time.Duration;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.resilience.annotation.EnableResilientMethods;

/**
 * Wires the two concurrency layers.
 *
 * <pre>
 * inbound limit      whole service   protects the heap         hand-rolled on Tomcat's executor (default) or in a servlet filter
 * provider bulkhead  one dependency  isolates a slow provider  Spring's @ConcurrencyLimit on PaymentProviderClient
 * </pre>
 */
@Configuration
@EnableResilientMethods // turns on @ConcurrencyLimit (and @Retryable)
@EnableConfigurationProperties(ConcurrencyConfig.InboundLimitProperties.class)
class ConcurrencyConfig {

    private static final Logger log = LoggerFactory.getLogger(ConcurrencyConfig.class);

    @Bean
    ConcurrencyLimiter inboundLimiter(InboundLimitProperties properties, MeterRegistry registry,
            @Value("${spring.threads.virtual.enabled:false}") boolean virtualThreads) {
        if (properties.maxConcurrent() > 0 && !virtualThreads) {
            // With platform threads the pool already caps concurrency, and a request waiting in this
            // filter would block a real OS thread: the opposite of what the limit is for.
            log.warn("Inbound limit is on but virtual threads are off: waiting requests will hold platform threads");
        }
        return new ConcurrencyLimiter("inbound", properties.maxConcurrent(), properties.maxWait(), registry);
    }

    /** Alternative: the limit in a servlet filter. The request waits after Tomcat has parsed it. */
    @Bean
    @ConditionalOnProperty(name = "lab.inbound-limit.mode", havingValue = "filter")
    FilterRegistrationBean<InboundConcurrencyLimitFilter> inboundConcurrencyLimitFilter(ConcurrencyLimiter inboundLimiter) {
        var registration = new FilterRegistrationBean<>(new InboundConcurrencyLimitFilter(inboundLimiter));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE); // before any other filter does work
        return registration;
    }

    /**
     * {@code mode}: {@code executor} (default, see {@link ExecutorInboundLimit}) or {@code filter}.
     * {@code maxWait < 0} waits forever (the reference POC's behavior; for comparison only).
     * {@code maxConcurrent <= 0} disables the limit (in-flight is still measured).
     */
    @ConfigurationProperties("lab.inbound-limit")
    record InboundLimitProperties(String mode, int maxConcurrent, Duration maxWait) {
    }
}
