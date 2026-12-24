package com.kinetix.payment.domain.exception;

import com.kinetix.payment.domain.entity.PaymentTransaction;

public class TopUpNotCancellableException extends DomainException {
    public static final String CODE = "TOP_UP_NOT_CANCELLABLE";

    private final String referenceNumber;
    private final PaymentTransaction.TransactionStatus currentStatus;

    public TopUpNotCancellableException(
        String referenceNumber,
        PaymentTransaction.TransactionStatus currentStatus,
        String message
    ) {
        super(message);
        this.referenceNumber = referenceNumber;
        this.currentStatus = currentStatus;
    }

    public String code() {
        return CODE;
    }

    public String referenceNumber() {
        return referenceNumber;
    }

    public PaymentTransaction.TransactionStatus currentStatus() {
        return currentStatus;
    }
}
