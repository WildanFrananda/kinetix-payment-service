package com.kinetix.payment.infrastructure.persistence;

import com.kinetix.payment.domain.entity.PaymentTransaction;
import com.kinetix.payment.domain.entity.TopUpHistoryPage;
import com.kinetix.payment.domain.port.PaymentTransactionRepositoryPort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Component
public class PaymentTransactionAdapter implements PaymentTransactionRepositoryPort {
    private final PaymentTransactionJpaRepository jpaRepository;

    public PaymentTransactionAdapter(PaymentTransactionJpaRepository jpaRepository) {
        this.jpaRepository = jpaRepository;
    }

    @Override
    public Optional<PaymentTransaction> findByReferenceNumber(String referenceNumber) {
        return jpaRepository.findByReferenceNumber(referenceNumber)
            .map(this::toDomain);
    }

    @Override
    public Optional<PaymentTransaction> findByReferenceNumberForUpdate(String referenceNumber) {
        return jpaRepository.findByReferenceNumberForUpdate(referenceNumber)
            .map(this::toDomain);
    }

    @Override
    public Optional<PaymentTransaction> findByPrincipalIdAndIdempotencyKey(String principalId, String idempotencyKey) {
        return jpaRepository.findByPrincipalIdAndIdempotencyKey(principalId, idempotencyKey)
            .map(this::toDomain);
    }

    @Override
    public List<PaymentTransaction> findPendingTopUpsOlderThan(Instant olderThan, int limit) {
        return jpaRepository.findPendingTopUpsOlderThan(olderThan, Limit.of(limit)).stream()
            .map(this::toDomain)
            .toList();
    }

    @Override
    public TopUpHistoryPage findCustomerTopUps(
        String principalId,
        PaymentTransaction.TransactionStatus status,
        int page,
        int pageSize
    ) {
        Page<PaymentTransactionJpaEntity> result = jpaRepository.findCustomerTopUps(
            principalId,
            status,
            PageRequest.of(page - 1, pageSize)
        );
        return new TopUpHistoryPage(
            result.getContent().stream().map(this::toDomain).toList(),
            page,
            pageSize,
            result.getTotalElements()
        );
    }

    @Override
    public BigDecimal pendingTopUpTotal(String principalId) {
        BigDecimal total = jpaRepository.sumOfPendingTopUps(principalId);
        return total == null ? BigDecimal.ZERO : total;
    }

    @Override
    public long pendingTopUpCount(String principalId) {
        return jpaRepository.countOfPendingTopUps(principalId);
    }

    @Override
    public Optional<String> findActivePendingTopUpReference(String principalId) {
        return jpaRepository.findActivePendingTopUpReferences(principalId, Limit.of(1)).stream().findFirst();
    }

    @Override
    public void markChecked(String referenceNumber, Instant checkedAt) {
        jpaRepository.markChecked(referenceNumber, checkedAt);
    }

    @Override
    public PaymentTransaction save(PaymentTransaction tx) {
        PaymentTransactionJpaEntity entity = new PaymentTransactionJpaEntity(
            tx.id(),
            tx.referenceNumber(),
            tx.externalTransactionId(),
            tx.principalId(),
            tx.type(),
            tx.method(),
            tx.amount(),
            tx.adminFee(),
            tx.status(),
            tx.gatewayResponse(),
            tx.createdAt(),
            tx.idempotencyKey(),
            tx.bank(),
            tx.attentionReason()
        );
        try {
            return toDomain(jpaRepository.saveAndFlush(entity));
        } catch (DataIntegrityViolationException violation) {
            throw ConstraintViolationTranslator.translate(violation);
        }
    }

    private PaymentTransaction toDomain(PaymentTransactionJpaEntity entity) {
        return new PaymentTransaction(
            entity.getId(),
            entity.getReferenceNumber(),
            entity.getExternalTransactionId(),
            entity.getPrincipalId(),
            entity.getType(),
            entity.getMethod(),
            entity.getAmount(),
            entity.getAdminFee(),
            entity.getStatus(),
            entity.getGatewayResponse(),
            entity.getCreatedAt(),
            entity.getIdempotencyKey(),
            entity.getBank(),
            entity.getAttentionReason()
        );
    }
}
