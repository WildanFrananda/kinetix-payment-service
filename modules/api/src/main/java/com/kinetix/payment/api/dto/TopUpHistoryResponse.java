package com.kinetix.payment.api.dto;

import com.kinetix.payment.domain.entity.TopUpHistoryPage;
import java.util.List;

public record TopUpHistoryResponse(
    List<TopUpHistoryItemResponse> items,
    int page,
    int pageSize,
    long totalCount
) {
    public static TopUpHistoryResponse from(TopUpHistoryPage history) {
        return new TopUpHistoryResponse(
            history.items().stream().map(TopUpHistoryItemResponse::from).toList(),
            history.page(),
            history.pageSize(),
            history.totalCount()
        );
    }
}
