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

/// Wires the two concurrency layers.
///
/// | Layer             | Scope          | Protects                 | Mechanism                                                    |
/// |-------------------|----------------|--------------------------|--------------------------------------------------------------|
/// | inbound limit     | whole service  | heap and latency         | hand-rolled, on Tomcat's executor (default) or in a filter   |
/// | provider bulkhead | one dependency | the other endpoints      | Spring's `@ConcurrencyLimit` on `PaymentProviderClient`      |
@Configuration
@EnableResilientMethods // turns on @ConcurrencyLimit (and @Retryable)
@EnableConfigurationProperties(ConcurrencyConfig.InboundLimitProperties.class)
class ConcurrencyConfig {

    private static final Logger log = LoggerFactory.getLogger(ConcurrencyConfig.class);

    @Bean
    ConcurrencyLimiter inboundLimiter(InboundLimitProperties properties, MeterRegistry registry,
            @Value("${spring.threads.virtual.enabled:false}") boolean virtualThreads) {
        if (properties.maxConcurrent() > 0 && !virtualThreads) {
            // The limit is meant for virtual threads; with platform threads the pool already caps concurrency.
            // Executor mode only wraps Tomcat's virtual thread executor, so here it would never be installed;
            // filter mode would work, but a waiting request would block a real OS thread.
            log.warn("Inbound limit is configured but virtual threads are off: executor mode does not apply, "
                    + "and in filter mode waiting requests hold platform threads");
        }
        return new ConcurrencyLimiter("inbound", properties.maxConcurrent(), properties.maxWait(), registry);
    }

    /// Alternative: the limit in a servlet filter. The request waits after Tomcat has parsed it.
    @Bean
    @ConditionalOnProperty(name = "lab.inbound-limit.mode", havingValue = "filter")
    FilterRegistrationBean<InboundConcurrencyLimitFilter> inboundConcurrencyLimitFilter(ConcurrencyLimiter inboundLimiter) {
        var registration = new FilterRegistrationBean<>(new InboundConcurrencyLimitFilter(inboundLimiter));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE); // before any other filter does work
        return registration;
    }

    /// - `mode`: `executor` (default, see [ExecutorInboundLimit]) or `filter`.
    /// - `maxConcurrent <= 0` disables the limit (requests in flight are still measured).
    /// - `maxWait < 0` waits forever: the reference POC's behavior, for comparison only.
    @ConfigurationProperties("lab.inbound-limit")
    record InboundLimitProperties(String mode, int maxConcurrent, Duration maxWait) {
    }
}
