package com.kinetix.payment.application;

import com.kinetix.payment.domain.entity.CustomerWallet;
import com.kinetix.payment.domain.entity.DriverWallet;
import com.kinetix.payment.domain.entity.EscrowHold;
import com.kinetix.payment.domain.entity.EscrowIdempotencyRecord;
import com.kinetix.payment.domain.entity.EscrowOperation;
import com.kinetix.payment.domain.entity.IdempotencyKeySource;
import com.kinetix.payment.domain.entity.MerchantWallet;
import com.kinetix.payment.domain.entity.PaymentTransaction;
import com.kinetix.payment.domain.entity.SuspenseWallet;
import com.kinetix.payment.domain.exception.DomainException;
import com.kinetix.payment.domain.exception.DuplicateIdempotencyKeyException;
import com.kinetix.payment.domain.exception.DuplicateOrderNumberException;
import com.kinetix.payment.domain.exception.IdempotencyConflictException;
import com.kinetix.payment.domain.exception.InsufficientBalanceException;
import com.kinetix.payment.domain.exception.OrderAlreadyUnwoundException;
import com.kinetix.payment.domain.port.AdvisoryLockPort;
import com.kinetix.payment.domain.port.CustomerWalletRepositoryPort;
import com.kinetix.payment.domain.port.DriverWalletRepositoryPort;
import com.kinetix.payment.domain.port.EscrowIdempotencyRepositoryPort;
import com.kinetix.payment.domain.port.EscrowRepositoryPort;
import com.kinetix.payment.domain.port.MerchantWalletRepositoryPort;
import com.kinetix.payment.domain.port.PaymentTransactionRepositoryPort;
import com.kinetix.payment.domain.port.SuspenseWalletRepositoryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class EscrowServiceTest {
    private static final String ORDER = "ORD-1001";
    private static final String CUSTOMER = "9f1d4a3e-1c62-4d0a-9a7b-2f5c8e0b41d7";
    private static final String MERCHANT = "3c9a77b1-58de-4a01-8f2e-6d4b19c0a8f3";
    private static final String DRIVER = "b7e2c05f-9a34-4c88-b1d6-0e7a3f52d914";
    private static final BigDecimal TOTAL = new BigDecimal("150000.00");
    private static final BigDecimal MERCHANT_AMOUNT = new BigDecimal("130000.00");
    private static final BigDecimal SHIPPING = new BigDecimal("20000.00");

    private EscrowRepositoryPort escrowRepository;
    private CustomerWalletRepositoryPort customerWalletRepository;
    private MerchantWalletRepositoryPort merchantWalletRepository;
    private DriverWalletRepositoryPort driverWalletRepository;
    private PaymentTransactionRepositoryPort paymentTransactionRepository;
    private SuspenseWalletRepositoryPort suspenseWalletRepository;
    private EscrowIdempotencyRepositoryPort idempotencyRepository;
    private AdvisoryLockPort advisoryLock;
    private EscrowService escrowService;

    @BeforeEach
    void setUp() {
        escrowRepository = mock(EscrowRepositoryPort.class);
        customerWalletRepository = mock(CustomerWalletRepositoryPort.class);
        merchantWalletRepository = mock(MerchantWalletRepositoryPort.class);
        driverWalletRepository = mock(DriverWalletRepositoryPort.class);
        paymentTransactionRepository = mock(PaymentTransactionRepositoryPort.class);
        suspenseWalletRepository = mock(SuspenseWalletRepositoryPort.class);
        idempotencyRepository = mock(EscrowIdempotencyRepositoryPort.class);
        advisoryLock = mock(AdvisoryLockPort.class);

        when(escrowRepository.save(any())).thenAnswer(call -> withId(call.getArgument(0), 42L));
        when(idempotencyRepository.save(any())).thenAnswer(call -> call.getArgument(0));
        when(suspenseWalletRepository.save(any())).thenAnswer(call -> call.getArgument(0));
        when(suspenseWalletRepository.findByPurposeForUpdate(any())).thenReturn(Optional.empty());
        when(merchantWalletRepository.findByMerchantPrincipalIdForUpdate(MERCHANT)).thenReturn(
            Optional.of(MerchantWallet.createInitial(MERCHANT).addPendingEscrow(MERCHANT_AMOUNT))
        );
        when(driverWalletRepository.findByDriverPrincipalIdForUpdate(DRIVER)).thenReturn(
            Optional.of(DriverWallet.createInitial(DRIVER).addPendingEscrow(SHIPPING))
        );

        escrowService = new EscrowService(
            escrowRepository,
            customerWalletRepository,
            merchantWalletRepository,
            driverWalletRepository,
            suspenseWalletRepository,
            paymentTransactionRepository,
            idempotencyRepository,
            new DirectTransactionRunner(),
            advisoryLock
        );
    }

    @Test
    void createEscrowHold_rejectsInsufficientCustomerBalance() {
        givenCustomerWallet(BigDecimal.ZERO);

        assertThrows(InsufficientBalanceException.class, () -> escrowService.createEscrowHold(command(TOTAL)));
    }

    @Test
    void createEscrowHold_successWhenBalanceSufficient() {
        givenCustomerWallet(new BigDecimal("200000.00"));

        EscrowOutcome outcome = escrowService.createEscrowHold(command(TOTAL));

        assertNotNull(outcome.hold());
        assertEquals(ORDER, outcome.hold().orderNumber());
        assertEquals(EscrowHold.EscrowStatus.HELD, outcome.hold().status());
        assertFalse(outcome.alreadyApplied());
        verify(customerWalletRepository).save(any());
        verify(merchantWalletRepository).save(any());
        verify(driverWalletRepository).save(any());
    }

    @Test
    void createEscrowHold_locksEveryWalletItChanges() {
        givenCustomerWallet(new BigDecimal("200000.00"));

        escrowService.createEscrowHold(command(TOTAL));

        verify(customerWalletRepository).findByCustomerPrincipalIdForUpdate(CUSTOMER);
        verify(merchantWalletRepository).findByMerchantPrincipalIdForUpdate(MERCHANT);
        verify(driverWalletRepository).findByDriverPrincipalIdForUpdate(DRIVER);
        verify(customerWalletRepository, never()).findByCustomerPrincipalId(any());
    }

    @Test
    void createEscrowHold_takesTheOrderLockBeforeItWritesAnything() {
        givenCustomerWallet(new BigDecimal("200000.00"));

        escrowService.createEscrowHold(command(TOTAL));

        InOrder beforeTheDedupeRow = inOrder(advisoryLock, idempotencyRepository);
        beforeTheDedupeRow.verify(advisoryLock).lockOrder(ORDER);
        beforeTheDedupeRow.verify(idempotencyRepository, atLeastOnce()).save(any());

        InOrder beforeTheDebit = inOrder(advisoryLock, customerWalletRepository);
        beforeTheDebit.verify(advisoryLock).lockOrder(ORDER);
        beforeTheDebit.verify(customerWalletRepository).findByCustomerPrincipalIdForUpdate(CUSTOMER);
    }

    @Test
    void releaseEscrow_takesTheOrderLockBeforeItWritesAnything() {
        givenExistingHold(EscrowHold.EscrowStatus.HELD);
        when(merchantWalletRepository.findByMerchantPrincipalIdForUpdate(MERCHANT))
            .thenReturn(
                Optional.of(MerchantWallet.createInitial(MERCHANT).addPendingEscrow(MERCHANT_AMOUNT))
            );

        escrowService.releaseEscrow(ORDER);

        InOrder order = inOrder(advisoryLock, idempotencyRepository);
        order.verify(advisoryLock).lockOrder(ORDER);
        order.verify(idempotencyRepository, atLeastOnce()).save(any());
    }

    @Test
    void refundEscrow_takesTheOrderLockBeforeItWritesAnything() {
        when(escrowRepository.findByOrderNumberForUpdate(ORDER)).thenReturn(Optional.empty());

        escrowService.refundEscrow(ORDER, "checkout never finished", null);

        InOrder beforeTheTombstone = inOrder(advisoryLock, idempotencyRepository);
        beforeTheTombstone.verify(advisoryLock).lockOrder(ORDER);
        beforeTheTombstone.verify(idempotencyRepository, atLeastOnce()).save(any());

        InOrder beforeTheHoldIsRead = inOrder(advisoryLock, escrowRepository);
        beforeTheHoldIsRead.verify(advisoryLock).lockOrder(ORDER);
        beforeTheHoldIsRead.verify(escrowRepository).findByOrderNumberForUpdate(ORDER);
    }

    @Test
    void createEscrowHold_neverInsertsACustomerWalletThatDoesNotExist() {
        when(customerWalletRepository.findByCustomerPrincipalIdForUpdate(CUSTOMER))
            .thenReturn(
                Optional.empty()
            );

        assertThrows(
            InsufficientBalanceException.class,
            () -> escrowService.createEscrowHold(command(TOTAL))
        );
        verify(customerWalletRepository, never()).save(any());
    }

    @Test
    void createEscrowHold_writesTheLedgerRowThatMakesADoubleChargeAnswerable() {
        givenCustomerWallet(new BigDecimal("200000.00"));

        escrowService.createEscrowHold(command(TOTAL));

        verify(paymentTransactionRepository).save(argThatIsCheckoutLedgerRow());
    }

    @Test
    void createEscrowHold_repeatUnderTheSameKeyTouchesNoWallet() {
        givenExistingHold(EscrowHold.EscrowStatus.HELD);
        givenRecordedCreate(fingerprintOf(TOTAL));

        EscrowOutcome outcome = escrowService.createEscrowHold(command(TOTAL));

        assertTrue(outcome.alreadyApplied());
        assertEquals(ORDER, outcome.hold().orderNumber());
        verify(customerWalletRepository, never()).save(any());
        verify(merchantWalletRepository, never()).save(any());
        verify(paymentTransactionRepository, never()).save(any());
    }

    @Test
    void createEscrowHold_repeatUnderTheSameKeyWithDifferentTermsIsRefused() {
        givenExistingHold(EscrowHold.EscrowStatus.HELD);
        givenRecordedCreate(fingerprintOf(TOTAL));

        assertThrows(
            IdempotencyConflictException.class,
            () -> escrowService.createEscrowHold(command(new BigDecimal("500000.00")))
        );
        verify(customerWalletRepository, never()).save(any());
    }

    @Test
    void createEscrowHold_repeatAtADifferentScaleIsTheSameRequest() {
        givenExistingHold(EscrowHold.EscrowStatus.HELD);
        givenRecordedCreate(fingerprintOf(new BigDecimal("150000")));

        EscrowOutcome outcome = escrowService.createEscrowHold(command(new BigDecimal("150000.00")));

        assertTrue(outcome.alreadyApplied());
    }

    @Test
    void createEscrowHold_repeatAgainstARefundedHoldIsRefusedRatherThanReplayed() {
        givenExistingHold(EscrowHold.EscrowStatus.REFUNDED);
        givenRecordedCreate(fingerprintOf(TOTAL));

        DomainException refusal = assertThrows(
            DomainException.class,
            () -> escrowService.createEscrowHold(command(TOTAL))
        );
        assertTrue(refusal.getMessage().contains("REFUNDED"));
        verify(customerWalletRepository, never()).save(any());
    }

    @Test
    void createEscrowHold_isRefusedOnceTheOrderHasBeenRefunded() {
        givenCustomerWallet(new BigDecimal("200000.00"));
        when(idempotencyRepository.existsFor(EscrowOperation.REFUND, ORDER)).thenReturn(true);

        assertThrows(
            OrderAlreadyUnwoundException.class,
            () -> escrowService.createEscrowHold(command(TOTAL))
        );
        verify(customerWalletRepository, never()).save(any());
    }

    @Test
    void createEscrowHold_losingTheKeyRaceReplaysTheWinnersAnswer() {
        givenCustomerWallet(new BigDecimal("200000.00"));
        givenExistingHold(EscrowHold.EscrowStatus.HELD);
        doThrow(new DuplicateIdempotencyKeyException("already recorded"))
            .when(idempotencyRepository).save(any());
        when(idempotencyRepository.find(EscrowOperation.CREATE_HOLD, "order:" + ORDER))
            .thenReturn(Optional.empty())
            .thenReturn(
                Optional.of(recordedCreate(fingerprintOf(TOTAL)))
            );

        EscrowOutcome outcome = escrowService.createEscrowHold(command(TOTAL));

        assertTrue(outcome.alreadyApplied());
    }

    @Test
    void createEscrowHold_aSecondKeyForTheSameOrderReplaysWhenTheTermsMatch() {
        givenCustomerWallet(new BigDecimal("200000.00"));
        givenExistingHold(EscrowHold.EscrowStatus.HELD);
        doThrow(new DuplicateOrderNumberException("an escrow hold already exists for this order"))
            .when(escrowRepository).save(any());

        EscrowOutcome outcome = escrowService.createEscrowHold(command(TOTAL, "hold:" + ORDER));

        assertTrue(outcome.alreadyApplied());
        assertEquals(ORDER, outcome.hold().orderNumber());
    }

    @Test
    void createEscrowHold_aSecondKeyForARefundedOrderIsRefused() {
        givenCustomerWallet(new BigDecimal("200000.00"));
        givenExistingHold(EscrowHold.EscrowStatus.REFUNDED);
        doThrow(new DuplicateOrderNumberException("an escrow hold already exists for this order"))
            .when(escrowRepository).save(any());

        assertThrows(
            DomainException.class,
            () -> escrowService.createEscrowHold(command(TOTAL, "hold:" + ORDER))
        );
    }

    @Test
    void releaseEscrow_refusesARefundedHoldInsteadOfPayingTheMerchantTwice() {
        givenExistingHold(EscrowHold.EscrowStatus.REFUNDED);

        assertThrows(DomainException.class, () -> escrowService.releaseEscrow(ORDER));
        verify(merchantWalletRepository, never()).save(any());
        verify(driverWalletRepository, never()).save(any());
    }

    @Test
    void releaseEscrow_repeatOnAReleasedHoldChangesNothing() {
        givenExistingHold(EscrowHold.EscrowStatus.RELEASED);

        EscrowOutcome outcome = escrowService.releaseEscrow(ORDER);

        assertTrue(outcome.alreadyApplied());
        verify(merchantWalletRepository, never()).save(any());
    }

    @Test
    void releaseEscrow_paysTheMerchantUnderTheHoldRowLock() {
        givenExistingHold(EscrowHold.EscrowStatus.HELD);
        when(merchantWalletRepository.findByMerchantPrincipalIdForUpdate(MERCHANT))
            .thenReturn(Optional.of(MerchantWallet.createInitial(MERCHANT).addPendingEscrow(MERCHANT_AMOUNT)));

        EscrowOutcome outcome = escrowService.releaseEscrow(ORDER);

        assertFalse(outcome.alreadyApplied());
        assertEquals(EscrowHold.EscrowStatus.RELEASED, outcome.hold().status());
        verify(escrowRepository).findByOrderNumberForUpdate(ORDER);
        verify(escrowRepository, never()).findByOrderNumber(ORDER);
    }

    @Test
    void refundEscrow_refusesAReleasedHoldWithAClassifiableFailure() {
        givenExistingHold(EscrowHold.EscrowStatus.RELEASED);

        assertThrows(DomainException.class, () -> escrowService.refundEscrow(ORDER, "cancelled", null));
        verify(customerWalletRepository, never()).save(any());
    }

    @Test
    void refundEscrow_repeatOnARefundedHoldCreditsNobodyASecondTime() {
        givenExistingHold(EscrowHold.EscrowStatus.REFUNDED);

        EscrowOutcome outcome = escrowService.refundEscrow(ORDER, "cancelled", null);

        assertTrue(outcome.alreadyApplied());
        verify(customerWalletRepository, never()).save(any());
    }

    @Test
    void refundEscrow_repeatOnATombstoneWithStillNoHoldAnswersAlreadyAppliedNotAFailure() {
        when(escrowRepository.findByOrderNumberForUpdate(ORDER)).thenReturn(Optional.empty());
        when(idempotencyRepository.find(EscrowOperation.REFUND, "order:" + ORDER))
            .thenReturn(
                Optional.of(
                    new EscrowIdempotencyRecord(
                        7L,
                        EscrowOperation.REFUND,
                        "order:" + ORDER,
                        IdempotencyKeySource.DERIVED,
                        ORDER,
                        EscrowRequestFingerprint.forRefund(ORDER),
                        null,
                        "checkout never finished",
                        Instant.now()
                    )
                )
            );

        EscrowOutcome outcome = escrowService.refundEscrow(ORDER, "checkout never finished", null);

        assertNull(outcome.hold());
        assertTrue(outcome.alreadyApplied());
        verify(customerWalletRepository, never()).save(any());
        verify(idempotencyRepository, never()).save(any());
    }

    @Test
    void refundEscrow_withNoHoldRecordsATombstone() {
        when(escrowRepository.findByOrderNumberForUpdate(ORDER)).thenReturn(Optional.empty());

        EscrowOutcome outcome = escrowService.refundEscrow(ORDER, "checkout never finished", null);

        assertNull(outcome.hold());
        assertFalse(outcome.alreadyApplied());
        verify(idempotencyRepository).save(argThatIsRefundTombstone());
    }

    @Test
    void refundEscrow_retryingATombstoneUnwindsAHoldThatCommittedAfterwards() {
        givenExistingHold(EscrowHold.EscrowStatus.HELD);
        when(customerWalletRepository.findByCustomerPrincipalIdForUpdate(CUSTOMER))
            .thenReturn(
                Optional.of(CustomerWallet.createInitial(CUSTOMER))
            );
        when(idempotencyRepository.find(EscrowOperation.REFUND, "order:" + ORDER))
            .thenReturn(
                Optional.of(
                    new EscrowIdempotencyRecord(
                        7L,
                        EscrowOperation.REFUND,
                        "order:" + ORDER,
                        IdempotencyKeySource.DERIVED,
                        ORDER,
                        EscrowRequestFingerprint.forRefund(ORDER),
                        null,
                        "checkout never finished",
                        Instant.now()
                    )
                )
            );

        EscrowOutcome outcome = escrowService.refundEscrow(ORDER, "checkout never finished", null);

        assertNotNull(outcome.hold());
        assertEquals(EscrowHold.EscrowStatus.REFUNDED, outcome.hold().status());
        verify(customerWalletRepository).save(any());
    }

    @Test
    void aHoldWithNoDriverHoldsTheShippingFeeInSuspenseRatherThanNowhere() {
        givenCustomerWallet(new BigDecimal("200000.00"));

        escrowService.createEscrowHold(driverlessCommand());

        ArgumentCaptor<SuspenseWallet> held = ArgumentCaptor.forClass(SuspenseWallet.class);
        verify(suspenseWalletRepository).save(held.capture());
        assertEquals(SuspenseWallet.UNASSIGNED_DRIVER_SHIPPING_FEE, held.getValue().purpose());
        assertEquals(0, SHIPPING.compareTo(held.getValue().pendingEscrowBalance()));
        assertEquals(0, BigDecimal.ZERO.compareTo(held.getValue().availableBalance()));
        verifyNoInteractions(driverWalletRepository);
    }

    @Test
    void everyRupiahTakenFromTheCustomerIsCreditedSomewhere() {
        givenCustomerWallet(new BigDecimal("200000.00"));
        when(merchantWalletRepository.findByMerchantPrincipalIdForUpdate(MERCHANT)).thenReturn(Optional.empty());

        escrowService.createEscrowHold(driverlessCommand());

        ArgumentCaptor<MerchantWallet> merchant = ArgumentCaptor.forClass(MerchantWallet.class);
        ArgumentCaptor<SuspenseWallet> suspense = ArgumentCaptor.forClass(SuspenseWallet.class);
        verify(merchantWalletRepository).save(merchant.capture());
        verify(suspenseWalletRepository).save(suspense.capture());

        BigDecimal credited = merchant.getValue().pendingEscrowBalance()
            .add(suspense.getValue().pendingEscrowBalance());
        assertEquals(
            0,
            TOTAL.compareTo(credited),
            "the customer was debited " + TOTAL + " but only " + credited + " was credited"
        );
    }

    @Test
    void releasingADriverlessHoldTurnsTheFeeIntoASettledDebtAndRecordsIt() {
        givenDriverlessHold(EscrowHold.EscrowStatus.HELD);
        when(merchantWalletRepository.findByMerchantPrincipalIdForUpdate(MERCHANT))
            .thenReturn(Optional.of(MerchantWallet.createInitial(MERCHANT).addPendingEscrow(MERCHANT_AMOUNT)));
        when(suspenseWalletRepository.findByPurposeForUpdate(SuspenseWallet.UNASSIGNED_DRIVER_SHIPPING_FEE))
            .thenReturn(
                Optional.of(
                    SuspenseWallet.createInitial(SuspenseWallet.UNASSIGNED_DRIVER_SHIPPING_FEE)
                        .addPendingEscrow(SHIPPING)
                )
            );

        escrowService.releaseEscrow(ORDER);

        ArgumentCaptor<SuspenseWallet> settled = ArgumentCaptor.forClass(SuspenseWallet.class);
        verify(suspenseWalletRepository).save(settled.capture());
        assertEquals(0, SHIPPING.compareTo(settled.getValue().availableBalance()));
        assertEquals(0, BigDecimal.ZERO.compareTo(settled.getValue().pendingEscrowBalance()));

        verify(paymentTransactionRepository).save(
            argThat(
                (PaymentTransaction t) ->
                    t.type() == PaymentTransaction.TransactionType.SHIPPING_FEE
                        && t.principalId().equals(SuspenseWallet.UNASSIGNED_DRIVER_SHIPPING_FEE)
                        && t.amount().compareTo(SHIPPING) == 0
            )
        );
    }

    @Test
    void refundingADriverlessHoldGivesTheHeldFeeBackSoItIsNotCountedTwice() {
        givenDriverlessHold(EscrowHold.EscrowStatus.HELD);
        when(suspenseWalletRepository.findByPurposeForUpdate(SuspenseWallet.UNASSIGNED_DRIVER_SHIPPING_FEE))
            .thenReturn(
                Optional.of(
                    SuspenseWallet.createInitial(SuspenseWallet.UNASSIGNED_DRIVER_SHIPPING_FEE)
                        .addPendingEscrow(SHIPPING)
                )
            );

        escrowService.refundEscrow(ORDER, "customer cancelled", null);

        ArgumentCaptor<SuspenseWallet> given = ArgumentCaptor.forClass(SuspenseWallet.class);
        verify(suspenseWalletRepository).save(given.capture());
        assertEquals(0, BigDecimal.ZERO.compareTo(given.getValue().pendingEscrowBalance()));
        assertEquals(0, BigDecimal.ZERO.compareTo(given.getValue().availableBalance()));
    }

    @Test
    void anOrderWithNoShippingFeeTouchesNoSuspenseBalance() {
        givenCustomerWallet(new BigDecimal("200000.00"));

        escrowService.createEscrowHold(
            new CreateEscrowHoldCommand(
                ORDER,
                CUSTOMER,
                MERCHANT,
                null,
                MERCHANT_AMOUNT,
                MERCHANT_AMOUNT,
                BigDecimal.ZERO,
                null,
                "fp-no-shipping"
            )
        );

        verifyNoInteractions(suspenseWalletRepository, driverWalletRepository);
    }

    @Test
    void aHoldWhosePartsDoNotAddUpToTheTotalIsRefused() {
        givenCustomerWallet(new BigDecimal("500000.00"));

        IllegalArgumentException refused = assertThrows(
            IllegalArgumentException.class,
            () ->
                escrowService.createEscrowHold(
                    new CreateEscrowHoldCommand(
                        ORDER,
                        CUSTOMER,
                        MERCHANT,
                        null,
                        TOTAL,
                        MERCHANT_AMOUNT,
                        new BigDecimal("5000.00"),
                        null,
                        "fp-unbalanced"
                    )
                )
        );
        assertTrue(refused.getMessage().contains("does not balance"), refused.getMessage());
        verifyNoInteractions(suspenseWalletRepository);
        verify(merchantWalletRepository, never()).save(any());
    }

    private CreateEscrowHoldCommand driverlessCommand() {
        return new CreateEscrowHoldCommand(
            ORDER,
            CUSTOMER,
            MERCHANT,
            null,
            TOTAL,
            MERCHANT_AMOUNT,
            SHIPPING,
            null,
            "fp-driverless"
        );
    }

    @Test
    void settlingADeliveredOrderPaysTheDriverOutOfWhatWasHeldPending() {
        givenHold(EscrowHold.EscrowStatus.HELD, null, null);
        givenSuspense(BigDecimal.ZERO, SHIPPING);

        EscrowOutcome outcome = escrowService.settleShippingFee(ORDER, DRIVER);

        assertFalse(outcome.alreadyApplied());
        assertEquals(DRIVER, outcome.hold().driverPrincipalId());
        assertNotNull(outcome.hold().shippingFeeSettledAt());
        assertEquals(0, savedDriverWallet().availableBalance().compareTo(SHIPPING));
        assertEquals(0, savedSuspense().pendingEscrowBalance().compareTo(BigDecimal.ZERO));
    }

    @Test
    void settlingAnAlreadyReleasedOrderDrainsTheSuspenseWallet() {
        givenHold(EscrowHold.EscrowStatus.RELEASED, null, null);
        givenSuspense(SHIPPING, BigDecimal.ZERO);
        givenFeeKeptForCourier();

        escrowService.settleShippingFee(ORDER, DRIVER);

        assertEquals(0, savedSuspense().availableBalance().compareTo(BigDecimal.ZERO));
        assertEquals(0, savedDriverWallet().availableBalance().compareTo(SHIPPING));
        verify(paymentTransactionRepository).save(
            argThat(
                (PaymentTransaction t) ->
                    t.referenceNumber().equals("escrow:shipping:" + ORDER + ":paid")
                        && t.principalId().equals(DRIVER)
                        && t.amount().compareTo(SHIPPING) == 0
            )
        );
    }

    @Test
    void aReleaseThatKeptNoFeeForACourierPaysNoneOutOfSuspense() {
        givenHold(EscrowHold.EscrowStatus.RELEASED, null, null);
        givenSuspense(SHIPPING, BigDecimal.ZERO);

        assertThrows(DomainException.class, () -> escrowService.settleShippingFee(ORDER, DRIVER));
        verify(suspenseWalletRepository, never()).save(any());
        verify(driverWalletRepository, never()).save(any());
        verify(escrowRepository, never()).save(any());
    }

    @Test
    void settlingBeforeTheReleasePaysUnderTheOrdersShippingReference() {
        givenHold(EscrowHold.EscrowStatus.HELD, null, null);
        givenSuspense(BigDecimal.ZERO, SHIPPING);

        escrowService.settleShippingFee(ORDER, DRIVER);

        verify(paymentTransactionRepository).save(
            argThat(
                (PaymentTransaction t) ->
                    t.referenceNumber().equals("escrow:shipping:" + ORDER) && t.principalId().equals(DRIVER)
            )
        );
    }

    @Test
    void suspenseCannotPayOutMoreThanItHolds() {
        givenHold(EscrowHold.EscrowStatus.RELEASED, null, null);
        givenSuspense(new BigDecimal("5000.00"), BigDecimal.ZERO);
        givenFeeKeptForCourier();

        assertThrows(
            IllegalArgumentException.class,
            () -> escrowService.settleShippingFee(ORDER, DRIVER)
        );
        verify(driverWalletRepository, never()).save(any());
    }

    @Test
    void settlingTwiceToTheSameDriverMovesNoMoreMoney() {
        givenHold(EscrowHold.EscrowStatus.RELEASED, DRIVER, Instant.now().minusSeconds(60));

        EscrowOutcome outcome = escrowService.settleShippingFee(ORDER, DRIVER);

        assertTrue(outcome.alreadyApplied());
        verify(driverWalletRepository, never()).save(any());
        verify(suspenseWalletRepository, never()).save(any());
    }

    @Test
    void aSettledShippingFeeCannotBeRePointedAtAnotherDriver() {
        givenHold(EscrowHold.EscrowStatus.RELEASED, DRIVER, Instant.now().minusSeconds(60));

        assertThrows(
            DomainException.class,
            () -> escrowService.settleShippingFee(ORDER, "0d4f6b2a-7c31-4e59-9a80-13b5cf27e604")
        );
        verify(driverWalletRepository, never()).save(any());
    }

    @Test
    void aReleasedHoldThatAlreadyPaidItsDriverIsNotPaidAgain() {
        givenHold(EscrowHold.EscrowStatus.RELEASED, DRIVER, null);

        assertThrows(DomainException.class, () -> escrowService.settleShippingFee(ORDER, DRIVER));
        verify(driverWalletRepository, never()).save(any());
    }

    @Test
    void aRefundedOrderHasNoShippingFeeLeftToPay() {
        givenHold(EscrowHold.EscrowStatus.REFUNDED, null, null);

        assertThrows(DomainException.class, () -> escrowService.settleShippingFee(ORDER, DRIVER));
        verify(driverWalletRepository, never()).save(any());
    }

    @Test
    void aFeeCannotBeSettledWithoutNamingADriver() {
        assertThrows(IllegalArgumentException.class, () -> escrowService.settleShippingFee(ORDER, " "));
    }

    @Test
    void aReleaseLeavesAnAlreadySettledFeeAlone() {
        givenHold(EscrowHold.EscrowStatus.HELD, DRIVER, Instant.now().minusSeconds(60));

        escrowService.releaseEscrow(ORDER);

        verify(merchantWalletRepository).save(any());
        verify(driverWalletRepository, never()).save(any());
        verify(suspenseWalletRepository, never()).save(any());
    }

    @Test
    void refundIsRefusedOnceTheDriverHasBeenPaid() {
        givenHold(EscrowHold.EscrowStatus.HELD, DRIVER, Instant.now().minusSeconds(60));

        assertThrows(
            DomainException.class,
            () -> escrowService.refundEscrow(ORDER, "customer changed their mind", null)
        );
        verify(customerWalletRepository, never()).save(any());
    }

    private void givenHold(EscrowHold.EscrowStatus status, String driver, Instant settledAt) {
        EscrowHold hold = new EscrowHold(
            42L,
            ORDER,
            CUSTOMER,
            MERCHANT,
            driver,
            TOTAL,
            MERCHANT_AMOUNT,
            SHIPPING,
            status,
            Instant.now(),
            null,
            settledAt,
            BigDecimal.ZERO
        );
        when(escrowRepository.findByOrderNumberForUpdate(ORDER)).thenReturn(Optional.of(hold));
        when(escrowRepository.findByOrderNumber(ORDER)).thenReturn(Optional.of(hold));
    }

    private void givenSuspense(BigDecimal available, BigDecimal pending) {
        when(
            suspenseWalletRepository.findByPurposeForUpdate(
                SuspenseWallet.UNASSIGNED_DRIVER_SHIPPING_FEE
            )
        ).thenReturn(
            Optional.of(
                new SuspenseWallet(
                    9L,
                    SuspenseWallet.UNASSIGNED_DRIVER_SHIPPING_FEE,
                    available,
                    pending,
                    "IDR",
                    Instant.now(),
                    Instant.now()
                )
            )
        );
    }

    private void givenFeeKeptForCourier() {
        when(paymentTransactionRepository.findByReferenceNumber("escrow:shipping:" + ORDER))
            .thenReturn(
                Optional.of(
                    new PaymentTransaction(
                        7L,
                        "escrow:shipping:" + ORDER,
                        null,
                        SuspenseWallet.UNASSIGNED_DRIVER_SHIPPING_FEE,
                        PaymentTransaction.TransactionType.SHIPPING_FEE,
                        PaymentTransaction.PaymentMethod.INTERNAL_WALLET,
                        SHIPPING,
                        BigDecimal.ZERO,
                        PaymentTransaction.TransactionStatus.SUCCESS,
                        null,
                        Instant.now(),
                        null,
                        null,
                        null
                    )
                )
            );
    }

    private DriverWallet savedDriverWallet() {
        ArgumentCaptor<DriverWallet> captor = ArgumentCaptor.forClass(DriverWallet.class);
        verify(driverWalletRepository).save(captor.capture());
        return captor.getValue();
    }

    private SuspenseWallet savedSuspense() {
        ArgumentCaptor<SuspenseWallet> captor = ArgumentCaptor.forClass(SuspenseWallet.class);
        verify(suspenseWalletRepository).save(captor.capture());
        return captor.getValue();
    }

    private void givenDriverlessHold(EscrowHold.EscrowStatus status) {
        EscrowHold hold = new EscrowHold(
            42L,
            ORDER,
            CUSTOMER,
            MERCHANT,
            null,
            TOTAL,
            MERCHANT_AMOUNT,
            SHIPPING,
            status,
            Instant.now(),
            null,
            null,
            BigDecimal.ZERO
        );
        when(escrowRepository.findByOrderNumberForUpdate(ORDER)).thenReturn(Optional.of(hold));
        when(escrowRepository.findByOrderNumber(ORDER)).thenReturn(Optional.of(hold));
    }

    private CreateEscrowHoldCommand command(BigDecimal total) {
        return command(total, null);
    }

    private CreateEscrowHoldCommand command(BigDecimal total, String idempotencyKey) {
        return new CreateEscrowHoldCommand(
            ORDER,
            CUSTOMER,
            MERCHANT,
            DRIVER,
            total,
            MERCHANT_AMOUNT,
            SHIPPING,
            idempotencyKey,
            fingerprintOf(total)
        );
    }

    private static String fingerprintOf(BigDecimal total) {
        return EscrowRequestFingerprint.forCreateHold(
            ORDER,
            CUSTOMER,
            MERCHANT,
            DRIVER,
            total,
            MERCHANT_AMOUNT,
            SHIPPING
        );
    }

    private void givenCustomerWallet(BigDecimal balance) {
        CustomerWallet wallet = balance.signum() == 0
            ? CustomerWallet.createInitial(CUSTOMER)
            : CustomerWallet.createInitial(CUSTOMER).topUp(balance);
        when(customerWalletRepository.findByCustomerPrincipalIdForUpdate(CUSTOMER))
            .thenReturn(Optional.of(wallet));
    }

    private void givenExistingHold(EscrowHold.EscrowStatus status) {
        EscrowHold hold = new EscrowHold(
            42L,
            ORDER,
            CUSTOMER,
            MERCHANT,
            DRIVER,
            TOTAL,
            MERCHANT_AMOUNT,
            SHIPPING,
            status,
            Instant.now(),
            null,
            null,
            BigDecimal.ZERO
        );
        when(escrowRepository.findByOrderNumberForUpdate(ORDER)).thenReturn(Optional.of(hold));
        when(escrowRepository.findByOrderNumber(ORDER)).thenReturn(Optional.of(hold));
    }

    private void givenRecordedCreate(String fingerprint) {
        when(idempotencyRepository.find(eq(EscrowOperation.CREATE_HOLD), any()))
            .thenReturn(Optional.of(recordedCreate(fingerprint)));
    }

    private static EscrowIdempotencyRecord recordedCreate(String fingerprint) {
        return new EscrowIdempotencyRecord(
            7L,
            EscrowOperation.CREATE_HOLD,
            "order:" + ORDER,
            IdempotencyKeySource.DERIVED,
            ORDER,
            fingerprint,
            42L,
            null,
            Instant.now()
        );
    }

    private static EscrowHold withId(EscrowHold hold, Long id) {
        return new EscrowHold(
            id,
            hold.orderNumber(),
            hold.customerPrincipalId(),
            hold.merchantPrincipalId(),
            hold.driverPrincipalId(),
            hold.totalOrderAmount(),
            hold.merchantAmount(),
            hold.shippingFeeAmount(),
            hold.status(),
            hold.createdAt(),
            hold.releasedAt(),
            hold.shippingFeeSettledAt(),
            hold.goodsRefundedAmount()
        );
    }

    private static PaymentTransaction argThatIsCheckoutLedgerRow() {
        return org.mockito.ArgumentMatchers.argThat(
            transaction ->
                transaction.type() == PaymentTransaction.TransactionType.CHECKOUT_PAYMENT
                    && transaction.referenceNumber().equals("escrow:hold:" + ORDER)
                    && transaction.principalId().equals(CUSTOMER)
                    && transaction.amount().compareTo(TOTAL) == 0
        );
    }

    private static EscrowIdempotencyRecord argThatIsRefundTombstone() {
        return org.mockito.ArgumentMatchers.argThat(
            record ->
                record != null && record.isTombstone() && record.orderNumber().equals(ORDER)
        );
    }
}
