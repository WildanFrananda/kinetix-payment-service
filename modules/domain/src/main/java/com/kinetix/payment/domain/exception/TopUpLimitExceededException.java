package com.kinetix.payment.domain.exception;

import java.math.BigDecimal;

public class TopUpLimitExceededException extends DomainException {
    public static final String TOP_UP_AMOUNT_BELOW_MINIMUM = "TOP_UP_AMOUNT_BELOW_MINIMUM";

    public static final String TOP_UP_AMOUNT = "TOP_UP_AMOUNT_ABOVE_LIMIT";

    public static final String WALLET_BALANCE = "WALLET_BALANCE_LIMIT_EXCEEDED";

    public static final String PENDING_TOP_UP_COUNT = "PENDING_TOP_UP_LIMIT_EXCEEDED";

    private final String code;

    private final BigDecimal limit;

    private final String referenceNumber;

    public TopUpLimitExceededException(String code, BigDecimal limit, String message) {
        this(code, limit, null, message);
    }

    public TopUpLimitExceededException(String code, BigDecimal limit, String referenceNumber, String message) {
        super(message);
        this.code = code;
        this.limit = limit;
        this.referenceNumber = referenceNumber;
    }

    public String code() {
        return code;
    }

    public BigDecimal limit() {
        return limit;
    }

    public String referenceNumber() {
        return referenceNumber;
    }
}
