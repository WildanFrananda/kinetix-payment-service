package com.kinetix.payment.api.dto;

import com.kinetix.payment.application.TopUpLimits;
import com.kinetix.payment.application.TopUpPolicySnapshot;
import com.kinetix.payment.domain.entity.PaymentTransaction.PaymentMethod;
import com.kinetix.payment.domain.gateway.VirtualAccountBank;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record TopUpPolicyResponse(
    String currency,
    BigDecimal maximumAmount,
    BigDecimal maximumWalletBalance,
    int maximumPendingCount,
    long activePendingCount,
    String activePendingReferenceNumber,
    Map<String, MethodPolicy> methods
) {
    private static final int LEDGER_SCALE = 2;

    public record MethodPolicy(
        BigDecimal minimumAmount,
        String adminFeeType,
        BigDecimal adminFeeAmount,
        int adminFeeBps,
        int expiryMinutes,
        List<String> supportedBanks
    ) {}

    public static TopUpPolicyResponse from(TopUpPolicySnapshot snapshot) {
        TopUpLimits limits = snapshot.limits();
        Map<String, MethodPolicy> methods = new LinkedHashMap<>();
        methods.put(
            PaymentMethod.MIDTRANS_VA.name(),
            new MethodPolicy(
                money(limits.minimumVaAmount()),
                "FLAT",
                money(limits.vaAdminFee()),
                0,
                limits.vaExpiryMinutes(),
                Arrays.stream(VirtualAccountBank.values()).map(Enum::name).toList()
            )
        );
        methods.put(
            PaymentMethod.MIDTRANS_QRIS.name(),
            new MethodPolicy(
                money(limits.minimumQrisAmount()),
                "PERCENTAGE_BPS_CEIL",
                money(BigDecimal.ZERO),
                limits.qrisAdminFeeBps(),
                limits.qrisExpiryMinutes(),
                List.of()
            )
        );
        return new TopUpPolicyResponse(
            "IDR",
            money(limits.maximumTopUp()),
            money(limits.maximumCustomerBalance()),
            limits.maximumPendingCount(),
            snapshot.activePendingCount(),
            snapshot.activePendingReferenceNumber(),
            methods
        );
    }

    private static BigDecimal money(BigDecimal amount) {
        return amount.setScale(LEDGER_SCALE, RoundingMode.UNNECESSARY);
    }
}
