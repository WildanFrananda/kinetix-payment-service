package com.kinetix.payment.domain.gateway;

public record GatewayCancel(
    GatewayCancelOutcome outcome,
    String externalTransactionId,
    String gatewayResponse,
    String detail
) {}
