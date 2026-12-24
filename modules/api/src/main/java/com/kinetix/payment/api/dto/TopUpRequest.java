package com.kinetix.payment.api.dto;

import com.kinetix.payment.domain.entity.PaymentTransaction;
import com.kinetix.payment.domain.gateway.VirtualAccountBank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;

public record TopUpRequest(
    @NotNull(message = "Amount is required")
    @Positive(message = "Amount must be positive")
    BigDecimal amount,

    @NotNull(message = "A payment method is required: MIDTRANS_VA or MIDTRANS_QRIS")
    PaymentTransaction.PaymentMethod paymentMethod,

    VirtualAccountBank bank
) {}
