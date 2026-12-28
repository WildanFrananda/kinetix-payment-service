package com.kinetix.payment.domain.entity;

import java.util.List;

public record TopUpHistoryPage(
    List<PaymentTransaction> items,
    int page,
    int pageSize,
    long totalCount
) {}
