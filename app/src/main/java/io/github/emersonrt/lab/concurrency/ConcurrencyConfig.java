package io.github.emersonrt.lab.concurrency;

import java.time.Duration;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.resilience.annotation.EnableResilientMethods;

/**
 * Wires the two concurrency layers.
 *
 * <p>The inbound limit covers the whole service and protects the heap and the latency. It is
 * hand-rolled on Tomcat's executor ({@link ExecutorInboundLimit}), because it has to act before the
 * request is parsed.
 *
 * <p>The provider bulkhead covers one dependency and protects the other endpoints from it. It is
 * Spring's {@code @ConcurrencyLimit} on {@code PaymentProviderClient}.
 *
 * <p>The servlet-filter mode used for comparison lives in the {@code comparison} package.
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
            // The limit is meant for virtual threads; with platform threads the pool already caps concurrency.
            // Executor mode only wraps Tomcat's virtual thread executor, so here it would never be installed;
            // filter mode would work, but a waiting request would block a real OS thread.
            log.warn("Inbound limit is configured but virtual threads are off: executor mode does not apply, "
                    + "and in filter mode waiting requests hold platform threads");
        }
        return new ConcurrencyLimiter("inbound", properties.maxConcurrent(), properties.maxWait(), registry);
    }

    /**
     * {@code mode} is {@code executor} (default, see {@link ExecutorInboundLimit}) or
     * {@code filter} (comparison only). {@code maxConcurrent <= 0} disables the limit; requests in
     * flight are still measured. {@code maxWait < 0} waits forever: the reference POC's behavior,
     * for comparison only.
     */
    @ConfigurationProperties("lab.inbound-limit")
    record InboundLimitProperties(String mode, int maxConcurrent, Duration maxWait) {
    }
}
