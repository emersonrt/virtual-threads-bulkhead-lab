package io.github.emersonrt.lab.payment;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class PaymentRepository {

    private final JdbcClient jdbc;

    PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insert(Payment payment) {
        jdbc.sql("""
                INSERT INTO payments (id, amount, currency, status, provider_reference, created_at)
                VALUES (:id, :amount, :currency, :status, :providerReference, :createdAt)
                """)
                .paramSource(payment)
                .update();
    }

    Optional<Payment> findById(UUID id) {
        return jdbc.sql("""
                SELECT id, amount, currency, status, provider_reference, created_at
                FROM payments WHERE id = :id
                """)
                .param("id", id)
                .query(Payment.class)
                .optional();
    }
}
