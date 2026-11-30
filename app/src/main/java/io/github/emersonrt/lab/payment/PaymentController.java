package io.github.emersonrt.lab.payment;

import java.net.URI;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Two endpoints with different dependencies, which is what makes the bulkhead visible:
 * <ul>
 *   <li>{@code POST /payments} calls the external provider (~150 ms) and writes to Postgres;</li>
 *   <li>{@code GET /payments/{id}} only reads from Postgres (~1 ms).</li>
 * </ul>
 */
@RestController
@RequestMapping("/payments")
class PaymentController {

    private final PaymentService service;

    PaymentController(PaymentService service) {
        this.service = service;
    }

    @PostMapping
    ResponseEntity<Payment> create(@RequestBody CreatePaymentRequest request) {
        Payment payment = service.create(request);
        return ResponseEntity.created(URI.create("/payments/" + payment.id())).body(payment);
    }

    @GetMapping("/{id}")
    ResponseEntity<Payment> find(@PathVariable UUID id) {
        return ResponseEntity.of(service.find(id));
    }
}
