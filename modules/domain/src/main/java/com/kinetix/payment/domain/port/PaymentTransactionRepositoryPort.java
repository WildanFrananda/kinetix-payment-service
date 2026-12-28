package com.kinetix.payment.domain.port;

import com.kinetix.payment.domain.entity.PaymentTransaction;
import com.kinetix.payment.domain.entity.TopUpHistoryPage;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface PaymentTransactionRepositoryPort {
    Optional<PaymentTransaction> findByReferenceNumber(String referenceNumber);

    Optional<PaymentTransaction> findByReferenceNumberForUpdate(String referenceNumber);

    Optional<PaymentTransaction> findByPrincipalIdAndIdempotencyKey(String principalId, String idempotencyKey);

    List<PaymentTransaction> findPendingTopUpsOlderThan(Instant olderThan, int limit);

    TopUpHistoryPage findCustomerTopUps(
        String principalId,
        PaymentTransaction.TransactionStatus status,
        int page,
        int pageSize
    );

    BigDecimal pendingTopUpTotal(String principalId);

    long pendingTopUpCount(String principalId);

    Optional<String> findActivePendingTopUpReference(String principalId);

    void markChecked(String referenceNumber, Instant checkedAt);

    PaymentTransaction save(PaymentTransaction transaction);
}
