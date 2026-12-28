package com.kinetix.payment.infrastructure.persistence;

import com.kinetix.payment.domain.entity.PaymentTransaction;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Optional;

public interface PaymentTransactionJpaRepository extends JpaRepository<PaymentTransactionJpaEntity, Long> {
    Optional<PaymentTransactionJpaEntity> findByReferenceNumber(String referenceNumber);

    Optional<PaymentTransactionJpaEntity> findByPrincipalIdAndIdempotencyKey(String principalId, String idempotencyKey);

    @Query(
        """
            SELECT t FROM PaymentTransactionJpaEntity t
            WHERE t.status = com.kinetix.payment.domain.entity.PaymentTransaction.TransactionStatus.PENDING
              AND t.type = com.kinetix.payment.domain.entity.PaymentTransaction.TransactionType.TOPUP
              AND t.createdAt < :olderThan
            ORDER BY t.lastCheckedAt ASC NULLS FIRST, t.createdAt ASC
            """
    )
    List<PaymentTransactionJpaEntity> findPendingTopUpsOlderThan(
        @Param("olderThan") Instant olderThan,
        Limit limit
    );

    @Query(
        """
            SELECT t FROM PaymentTransactionJpaEntity t
            WHERE t.principalId = :principalId
              AND t.type = com.kinetix.payment.domain.entity.PaymentTransaction.TransactionType.TOPUP
              AND (:status IS NULL OR t.status = :status)
            ORDER BY t.createdAt DESC, t.id DESC
            """
    )
    Page<PaymentTransactionJpaEntity> findCustomerTopUps(
        @Param("principalId") String principalId,
        @Param("status") PaymentTransaction.TransactionStatus status,
        Pageable pageable
    );

    @Query(
        """
            SELECT SUM(t.amount) FROM PaymentTransactionJpaEntity t
            WHERE t.principalId = :principalId
              AND t.status = com.kinetix.payment.domain.entity.PaymentTransaction.TransactionStatus.PENDING
              AND t.type = com.kinetix.payment.domain.entity.PaymentTransaction.TransactionType.TOPUP
            """
    )
    BigDecimal sumOfPendingTopUps(@Param("principalId") String principalId);

    @Query(
        """
            SELECT COUNT(t) FROM PaymentTransactionJpaEntity t
            WHERE t.principalId = :principalId
              AND t.status = com.kinetix.payment.domain.entity.PaymentTransaction.TransactionStatus.PENDING
              AND t.type = com.kinetix.payment.domain.entity.PaymentTransaction.TransactionType.TOPUP
            """
    )
    long countOfPendingTopUps(@Param("principalId") String principalId);

    @Query(
        """
            SELECT t.referenceNumber FROM PaymentTransactionJpaEntity t
            WHERE t.principalId = :principalId
              AND t.status = com.kinetix.payment.domain.entity.PaymentTransaction.TransactionStatus.PENDING
              AND t.type = com.kinetix.payment.domain.entity.PaymentTransaction.TransactionType.TOPUP
            ORDER BY t.createdAt DESC
            """
    )
    List<String> findActivePendingTopUpReferences(@Param("principalId") String principalId, Limit limit);

    @Modifying
    @Query(
        value = """
            UPDATE payment_transactions SET last_checked_at = :checkedAt
            WHERE reference_number = :referenceNumber
            """,
        nativeQuery = true
    )
    int markChecked(
        @Param("referenceNumber") String referenceNumber,
        @Param("checkedAt") Instant checkedAt
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM PaymentTransactionJpaEntity t WHERE t.referenceNumber = :referenceNumber")
    Optional<PaymentTransactionJpaEntity> findByReferenceNumberForUpdate(
        @Param("referenceNumber") String referenceNumber
    );
}
