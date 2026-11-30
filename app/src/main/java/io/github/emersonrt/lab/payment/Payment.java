package io.github.emersonrt.lab.payment;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

record Payment(
        UUID id,
        BigDecimal amount,
        String currency,
        String status,
        String providerReference,
        OffsetDateTime createdAt) {
}
