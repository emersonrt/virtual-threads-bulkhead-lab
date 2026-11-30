package io.github.emersonrt.lab.concurrency.comparison;

import io.github.emersonrt.lab.concurrency.ConcurrencyLimiter;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Comparison only. Registers {@link InboundConcurrencyLimitFilter} when
 * {@code lab.inbound-limit.mode=filter}. With the default mode ({@code executor}) nothing in this
 * package is loaded.
 */
@Configuration
@ConditionalOnProperty(name = "lab.inbound-limit.mode", havingValue = "filter")
class FilterInboundLimit {

    @Bean
    FilterRegistrationBean<InboundConcurrencyLimitFilter> inboundConcurrencyLimitFilter(ConcurrencyLimiter inboundLimiter) {
        var registration = new FilterRegistrationBean<>(new InboundConcurrencyLimitFilter(inboundLimiter));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE); // before any other filter does work
        return registration;
    }
}
