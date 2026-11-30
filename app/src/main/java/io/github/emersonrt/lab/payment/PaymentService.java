package io.github.emersonrt.lab.payment;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;

@Service
class PaymentService {

    private final PaymentProviderClient provider;
    private final PaymentRepository repository;

    PaymentService(PaymentProviderClient provider, PaymentRepository repository) {
        this.provider = provider;
        this.repository = repository;
    }

    /**
     * Authorizes the payment with the provider, then stores it.
     *
     * <p>Deliberately not {@code @Transactional}: a transaction around the provider call would hold
     * a database connection for the whole ~150 ms call. By Little's Law, that is 1,000 payments/s ×
     * 0.15 s = 150 connections busy, far above the pool of 20. Outside the call, the insert holds a
     * connection for a few milliseconds: 1,000/s × 0.005 s = 5 connections.
     */
    Payment create(CreatePaymentRequest request) {
        UUID id = UUID.randomUUID();
        var authorization = provider.authorize(id, request.amount(), request.currency());

        var payment = new Payment(
                id,
                request.amount(),
                request.currency(),
                authorization.status(),
                authorization.authorizationId(),
                OffsetDateTime.now(ZoneOffset.UTC));
        repository.insert(payment);
        return payment;
    }

    Optional<Payment> find(UUID id) {
        return repository.findById(id);
    }
}
