package io.github.emersonrt.lab.payment;

import java.math.BigDecimal;

record CreatePaymentRequest(BigDecimal amount, String currency) {
}
