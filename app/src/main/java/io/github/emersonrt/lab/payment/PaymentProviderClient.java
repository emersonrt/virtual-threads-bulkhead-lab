package io.github.emersonrt.lab.payment;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.resilience.annotation.ConcurrencyLimit;
import org.springframework.resilience.annotation.ConcurrencyLimit.ThrottlePolicy;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Client for the external payment provider (a WireMock stub in this project).
 *
 * <p><b>Bulkhead:</b> Spring Framework 7's {@code @ConcurrencyLimit}, placed on the <i>class</i>.
 * At class level, every method of this bean shares one budget, so the limit applies to the
 * dependency as a whole, no matter how many endpoints call it. With {@code REJECT}, a call over
 * the limit fails at once with {@code InvocationRejectedException} (mapped to 503) instead of
 * queueing behind a slow provider.
 *
 * <p>{@code -1} means no limit. ({@code 0} would mean "reject everything".)
 */
@Component
@ConcurrencyLimit(limitString = "${lab.provider-bulkhead.max-concurrent}", policy = ThrottlePolicy.REJECT)
public class PaymentProviderClient {

    private final RestClient restClient;
    // @ConcurrencyLimit exposes no metrics; this counts the calls it let through.
    private final AtomicInteger inFlight = new AtomicInteger();

    PaymentProviderClient(
            RestClient.Builder builder,
            MeterRegistry registry,
            @Value("${lab.payment-provider.base-url}") String baseUrl,
            @Value("${lab.payment-provider.connect-timeout}") Duration connectTimeout,
            @Value("${lab.payment-provider.read-timeout}") Duration readTimeout) {

        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                // The JDK client's default executor is a cached pool of platform threads.
                // Virtual threads keep it from becoming a hidden, unbounded thread pool.
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();
        var requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(readTimeout);

        this.restClient = builder.baseUrl(baseUrl).requestFactory(requestFactory).build();
        Gauge.builder("lab.provider.in_flight", inFlight, AtomicInteger::get)
                .description("Calls to the payment provider in progress (admitted by the bulkhead)")
                .register(registry);
    }

    public Authorization authorize(UUID paymentId, BigDecimal amount, String currency) {
        inFlight.incrementAndGet();
        try {
            return restClient.post()
                    .uri("/v1/authorizations")
                    .body(new AuthorizationRequest(paymentId, amount, currency))
                    .retrieve()
                    .body(Authorization.class);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    record AuthorizationRequest(UUID paymentId, BigDecimal amount, String currency) {
    }

    public record Authorization(String authorizationId, String status) {
    }
}
