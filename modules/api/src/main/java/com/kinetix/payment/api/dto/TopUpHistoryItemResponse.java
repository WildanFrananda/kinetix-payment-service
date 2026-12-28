package com.kinetix.payment.api.dto;

import com.kinetix.payment.domain.entity.PaymentTransaction;
import java.math.BigDecimal;
import java.time.Instant;

public record TopUpHistoryItemResponse(
    String referenceNumber,
    String status,
    BigDecimal amount,
    BigDecimal adminFee,
    BigDecimal totalAmount,
    String paymentMethod,
    String bank,
    Instant createdAt
) {
    public static TopUpHistoryItemResponse from(PaymentTransaction transaction) {
        return new TopUpHistoryItemResponse(
            transaction.referenceNumber(),
            transaction.status().name(),
            transaction.amount(),
            transaction.adminFee(),
            transaction.totalChargedAmount(),
            transaction.method().name(),
            transaction.bank() == null ? null : transaction.bank().name(),
            transaction.createdAt()
        );
    }
}
