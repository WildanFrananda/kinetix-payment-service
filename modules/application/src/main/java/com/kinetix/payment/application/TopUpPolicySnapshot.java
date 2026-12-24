package com.kinetix.payment.application;

public record TopUpPolicySnapshot(
    TopUpLimits limits,
    long activePendingCount,
    String activePendingReferenceNumber
) {}
