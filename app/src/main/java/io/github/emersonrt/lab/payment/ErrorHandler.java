package io.github.emersonrt.lab.payment;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.resilience.InvocationRejectedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;

@RestControllerAdvice
class ErrorHandler {

    private static final Logger log = LoggerFactory.getLogger(ErrorHandler.class);

    private final Counter bulkheadRejections;

    ErrorHandler(MeterRegistry registry) {
        this.bulkheadRejections = Counter.builder("lab.provider.rejected")
                .description("Calls rejected by the payment provider bulkhead")
                .register(registry);
    }

    /** Provider bulkhead full: fail fast and tell the client when to come back. */
    @ExceptionHandler(InvocationRejectedException.class)
    ResponseEntity<ProblemDetail> bulkheadFull(InvocationRejectedException e) {
        bulkheadRejections.increment();
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "Payment provider is at its concurrency limit, retry later");
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "1").body(problem);
    }

    /** Provider timed out or returned an error. */
    @ExceptionHandler(RestClientException.class)
    ProblemDetail providerFailed(RestClientException e) {
        log.debug("Payment provider call failed: {}", e.toString()); // debug: under failure this fires per request
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, "Payment provider failed");
    }
}
