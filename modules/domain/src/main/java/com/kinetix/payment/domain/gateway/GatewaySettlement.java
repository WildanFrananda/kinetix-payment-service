package com.kinetix.payment.domain.gateway;

public enum GatewaySettlement {
    SETTLED,
    PENDING,
    FAILED,
    EXPIRED,
    CANCELLED,
    NOT_FOUND,
    UNKNOWN
}
