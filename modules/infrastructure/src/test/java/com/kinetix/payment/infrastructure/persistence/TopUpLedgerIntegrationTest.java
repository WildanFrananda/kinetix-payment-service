package com.kinetix.payment.infrastructure.persistence;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.kinetix.payment.application.CreateEscrowHoldCommand;
import com.kinetix.payment.application.EscrowRequestFingerprint;
import com.kinetix.payment.application.EscrowService;
import com.kinetix.payment.application.SettlementOutcome;
import com.kinetix.payment.application.TopUpCommand;
import com.kinetix.payment.application.TopUpLimits;
import com.kinetix.payment.application.TopUpOutcome;
import com.kinetix.payment.application.TopUpService;
import com.kinetix.payment.domain.entity.AttentionReason;
import com.kinetix.payment.domain.entity.CustomerWallet;
import com.kinetix.payment.domain.entity.PaymentTransaction;
import com.kinetix.payment.domain.entity.PaymentTransaction.PaymentMethod;
import com.kinetix.payment.domain.entity.PaymentTransaction.TransactionStatus;
import com.kinetix.payment.domain.exception.GatewayRefusedException;
import com.kinetix.payment.domain.exception.IdempotencyConflictException;
import com.kinetix.payment.domain.exception.TopUpLimitExceededException;
import com.kinetix.payment.domain.gateway.GatewayCharge;
import com.kinetix.payment.domain.gateway.GatewayChargeOutcome;
import com.kinetix.payment.domain.gateway.GatewayChargeRequest;
import com.kinetix.payment.domain.gateway.GatewaySettlement;
import com.kinetix.payment.domain.gateway.GatewayStatus;
import com.kinetix.payment.domain.gateway.PaymentInstructions;
import com.kinetix.payment.domain.gateway.VirtualAccountBank;
import com.kinetix.payment.domain.port.AdvisoryLockPort;
import com.kinetix.payment.domain.port.CustomerWalletRepositoryPort;
import com.kinetix.payment.domain.port.PaymentGatewayPort;
import com.kinetix.payment.domain.port.TransactionRunnerPort;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

@SpringBootTest(classes = PersistenceTestApplication.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "PAYMENT_TEST_DB_URL", matches = ".+")
@TestPropertySource(properties = {
    "spring.datasource.url=${PAYMENT_TEST_DB_URL}",
    "spring.datasource.username=${PAYMENT_TEST_DB_USERNAME}",
    "spring.datasource.password=${PAYMENT_TEST_DB_PASSWORD}",
    "spring.liquibase.enabled=false",
    "spring.jpa.hibernate.ddl-auto=validate"
})
class TopUpLedgerIntegrationTest {
    private static final BigDecimal AMOUNT = new BigDecimal("150000.00");

    private static final BigDecimal VA_FEE = new BigDecimal("4500.00");

    private static final BigDecimal LIMIT = new BigDecimal("2000000");

    @Autowired private TransactionRunnerPort transactionRunner;
    @Autowired private AdvisoryLockPort advisoryLock;
    @Autowired private CustomerWalletAdapter customerWalletRepository;
    @Autowired private PaymentTransactionAdapter paymentTransactionRepository;
    @Autowired private PaymentTransactionJpaRepository jpaRepository;
    @Autowired private EscrowAdapter escrowRepository;
    @Autowired private MerchantWalletAdapter merchantWalletRepository;
    @Autowired private DriverWalletAdapter driverWalletRepository;
    @Autowired private SuspenseWalletAdapter suspenseWalletRepository;
    @Autowired private EscrowIdempotencyAdapter idempotencyRepository;

    private final List<PaymentTransaction> alarms = new CopyOnWriteArrayList<>();

    @Test
    void aNotificationThatSettlesBeforeTheChargeReplyIsSavedIsNeitherRevertedNorCreditedTwice() {
        String customer = principal();
        AtomicReference<TopUpService> service = new AtomicReference<>();
        service.set(
            topUps(
                new ScriptedGateway(
                    request -> {
                        service.get().settle(request.referenceNumber());
                        return accepted(request);
                    },
                    reference -> settled(reference, AMOUNT.add(VA_FEE))
                )
            )
        );

        String reference = service.get().requestTopUp(vaTopUp(customer, AMOUNT)).transaction().referenceNumber();
        TransactionStatus afterTheReply = paymentTransactionRepository.findByReferenceNumber(reference)
            .orElseThrow()
            .status();
        service.get().settle(reference);
        BigDecimal balance = balanceOf(customer);

        assertAll(
            () -> assertEquals(
                TransactionStatus.SUCCESS,
                afterTheReply,
                "the charge reply overwrote a settled top-up with its stale PENDING copy"
            ),
            () -> assertEquals(
                0,
                AMOUNT.compareTo(balance),
                "one paid top-up of " + AMOUNT + " left the wallet holding " + balance
            )
        );
    }

    @Test
    void theFirstAnswerCarriesTheAmountTheWayTheLedgerStoresIt() {
        TopUpService service = topUps(new ScriptedGateway(TopUpLedgerIntegrationTest::accepted, reference -> null));

        PaymentTransaction first = service.requestTopUp(vaTopUp(principal(), new BigDecimal("150000")))
            .transaction();
        PaymentTransaction stored = paymentTransactionRepository.findByReferenceNumber(first.referenceNumber())
            .orElseThrow();

        assertEquals(stored.amount().toPlainString(), first.amount().toPlainString());
        assertEquals("150000.00", first.amount().toPlainString());
    }

    @Test
    void theBankIsStoredAndAReplayForAnotherBankIsAConflict() {
        TopUpService service = topUps(new ScriptedGateway(TopUpLedgerIntegrationTest::accepted, reference -> null));
        String customer = principal();
        String key = "bank:" + UUID.randomUUID();

        String reference = service.requestTopUp(
            new TopUpCommand(customer, key, AMOUNT, PaymentMethod.MIDTRANS_VA, VirtualAccountBank.BRI)
        ).transaction().referenceNumber();

        assertEquals(
            VirtualAccountBank.BRI,
            paymentTransactionRepository.findByReferenceNumber(reference).orElseThrow().bank()
        );
        assertThrows(
            IdempotencyConflictException.class,
            () -> service.requestTopUp(
                new TopUpCommand(customer, key, AMOUNT, PaymentMethod.MIDTRANS_VA, VirtualAccountBank.BNI)
            )
        );
    }

    @Test
    void aTopUpThatWouldOverfillTheWalletIsRefusedBeforeAnythingIsRecorded() {
        String customer = principal();
        seedCustomer(customer, new BigDecimal("1950000.00"));
        String key = "full:" + UUID.randomUUID();
        TopUpService service = topUps(
            new ScriptedGateway(
                request -> {
                    throw new AssertionError("the gateway was asked to charge a top-up the wallet has no room for");
                },
                reference -> null
            )
        );

        assertThrows(
            TopUpLimitExceededException.class,
            () -> service.requestTopUp(
                new TopUpCommand(customer, key, AMOUNT, PaymentMethod.MIDTRANS_VA, VirtualAccountBank.BCA)
            )
        );

        assertTrue(paymentTransactionRepository.findByPrincipalIdAndIdempotencyKey(customer, key).isEmpty());
    }

    @Test
    void aSettlementForAnotherAmountIsSetAsideCreditsNothingAndLeavesTheSweep() {
        String customer = principal();
        seedCustomer(customer, new BigDecimal("100000.00"));
        String reference = pendingTopUp(customer, AMOUNT);
        TopUpService service = topUps(
            new ScriptedGateway(request -> null, ref -> settled(ref, new BigDecimal("15000.00")))
        );

        SettlementOutcome outcome = service.settle(reference);

        PaymentTransaction stored = paymentTransactionRepository.findByReferenceNumber(reference).orElseThrow();
        List<String> swept = paymentTransactionRepository
            .findPendingTopUpsOlderThan(Instant.now().plusSeconds(1), 100_000)
            .stream()
            .map(PaymentTransaction::referenceNumber)
            .toList();
        assertAll(
            () -> assertFalse(outcome.credited()),
            () -> assertEquals(TransactionStatus.NEEDS_ATTENTION, stored.status()),
            () -> assertEquals(AttentionReason.AMOUNT_MISMATCH, stored.attentionReason()),
            () -> assertEquals(0, new BigDecimal("100000.00").compareTo(balanceOf(customer))),
            () -> assertEquals(List.of(reference), alarms.stream().map(PaymentTransaction::referenceNumber).toList()),
            () -> assertFalse(swept.contains(reference), "a top-up set aside for attention is still swept")
        );
    }

    @Test
    void aTopUpPaidAfterARefundFilledTheWalletIsCreditedInFull() {
        String customer = principal();
        String order = "ORD-LEDGER-" + UUID.randomUUID();
        BigDecimal checkout = new BigDecimal("1500000.00");
        BigDecimal topUp = new BigDecimal("1500000.00");
        seedCustomer(customer, LIMIT);
        EscrowService escrow = escrow();
        escrow.createEscrowHold(heldWithoutADriver(order, customer, checkout));
        TopUpService service = topUps(
            new ScriptedGateway(TopUpLedgerIntegrationTest::accepted, reference -> settled(reference, topUp.add(VA_FEE)))
        );
        String reference = service.requestTopUp(vaTopUp(customer, topUp)).transaction().referenceNumber();
        escrow.refundEscrow(order, "cancelled by the buyer", "refund:" + order);
        BigDecimal refunded = balanceOf(customer);

        SettlementOutcome outcome = service.settle(reference);

        PaymentTransaction stored = paymentTransactionRepository.findByReferenceNumber(reference).orElseThrow();
        TopUpLimitExceededException next = assertThrows(
            TopUpLimitExceededException.class,
            () -> service.requestTopUp(vaTopUp(customer, new BigDecimal("20000")))
        );
        assertAll(
            () -> assertEquals(0, LIMIT.compareTo(refunded), "the refund did not fill the wallet to the limit"),
            () -> assertTrue(outcome.credited(), "a top-up the gateway reports paid was not credited"),
            () -> assertEquals(TransactionStatus.SUCCESS, stored.status()),
            () -> assertNull(stored.attentionReason()),
            () -> assertEquals(0, new BigDecimal("3500000.00").compareTo(balanceOf(customer))),
            () -> assertTrue(alarms.isEmpty(), "a paid top-up raised the attention alarm"),
            () -> assertEquals(TopUpLimitExceededException.WALLET_BALANCE, next.code())
        );
    }

    @Test
    void ofTwoTopUpsStartedTogetherWhoseSumCrossesTheLimitOnlyOneReachesTheGateway() throws Exception {
        String customer = principal();
        BigDecimal each = new BigDecimal("1200000");
        List<GatewayChargeRequest> charged = new CopyOnWriteArrayList<>();
        TopUpService service = topUpsWithPendingLimit(
            5,
            new RendezvousCustomerWallets(customerWalletRepository, 2, Duration.ofSeconds(2)),
            new ScriptedGateway(
                request -> {
                    charged.add(request);
                    return accepted(request);
                },
                reference -> null
            )
        );
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService callers = Executors.newFixedThreadPool(2);
        List<Future<TopUpOutcome>> attempts = new ArrayList<>();
        try {
            for (int caller = 0; caller < 2; caller++) {
                attempts.add(
                    callers.submit(() -> {
                        start.await();
                        return service.requestTopUp(vaTopUp(customer, each));
                    })
                );
            }

            start.countDown();

            List<TopUpOutcome> accepted = new ArrayList<>();
            List<String> refused = new ArrayList<>();
            for (Future<TopUpOutcome> attempt : attempts) {
                try {
                    accepted.add(attempt.get(30, TimeUnit.SECONDS));
                } catch (ExecutionException failed) {
                    if (!(failed.getCause() instanceof TopUpLimitExceededException limit)) {
                        throw failed;
                    }

                    refused.add(limit.code());
                }
            }

            assertAll(
                () -> assertEquals(
                    1,
                    charged.size(),
                    "two top-ups of " + each + " started together into an empty wallet both reached the gateway"
                ),
                () -> assertEquals(1, accepted.size()),
                () -> assertEquals(List.of(TopUpLimitExceededException.WALLET_BALANCE), refused),
                () -> assertEquals(
                    1,
                    paymentTransactionRepository.findPendingTopUpsOlderThan(Instant.now().plusSeconds(1), 100_000)
                        .stream()
                        .filter(transaction -> transaction.principalId().equals(customer))
                        .count(),
                    "the refused top-up was recorded"
                )
            );
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    void aTopUpAwaitingPaymentHoldsItsRoomUntilTheGatewayExpiresIt() {
        String customer = principal();
        TopUpService service = topUpsWithPendingLimit(
            5,
            customerWalletRepository,
            new ScriptedGateway(TopUpLedgerIntegrationTest::accepted, reference -> concluded(GatewaySettlement.EXPIRED))
        );
        String first = service.requestTopUp(vaTopUp(customer, new BigDecimal("1500000")))
            .transaction()
            .referenceNumber();

        TopUpLimitExceededException refused = assertThrows(
            TopUpLimitExceededException.class,
            () -> service.requestTopUp(vaTopUp(customer, new BigDecimal("1000000")))
        );
        service.settle(first);
        TopUpOutcome afterExpiry = service.requestTopUp(vaTopUp(customer, new BigDecimal("1000000")));

        assertAll(
            () -> assertEquals(TopUpLimitExceededException.WALLET_BALANCE, refused.code()),
            () -> assertEquals(
                TransactionStatus.EXPIRED,
                paymentTransactionRepository.findByReferenceNumber(first).orElseThrow().status()
            ),
            () -> assertEquals(TransactionStatus.PENDING, afterExpiry.transaction().status())
        );
    }

    @Test
    void aTopUpAwaitingPaymentHoldsItsRoomUntilTheGatewaySaysItFailed() {
        String customer = principal();
        TopUpService service = topUpsWithPendingLimit(
            5,
            customerWalletRepository,
            new ScriptedGateway(TopUpLedgerIntegrationTest::accepted, reference -> concluded(GatewaySettlement.FAILED))
        );
        String first = service.requestTopUp(vaTopUp(customer, LIMIT)).transaction().referenceNumber();

        assertThrows(
            TopUpLimitExceededException.class,
            () -> service.requestTopUp(vaTopUp(customer, new BigDecimal("20000")))
        );
        service.settle(first);
        TopUpOutcome afterFailure = service.requestTopUp(vaTopUp(customer, LIMIT));

        assertEquals(TransactionStatus.PENDING, afterFailure.transaction().status());
    }

    @Test
    void cancellingAnActivePendingTopUpImmediatelyFreesTheSlotAndPersistsAdminFee() {
        String customer = principal();
        TopUpService service = topUps(
            new ScriptedGateway(TopUpLedgerIntegrationTest::accepted, reference -> settled(reference, AMOUNT.add(VA_FEE)))
        );
        TopUpOutcome first = service.requestTopUp(vaTopUp(customer, AMOUNT));
        String firstRef = first.transaction().referenceNumber();

        TopUpLimitExceededException blocked = assertThrows(
            TopUpLimitExceededException.class,
            () -> service.requestTopUp(vaTopUp(customer, AMOUNT))
        );
        TopUpOutcome cancelled = service.cancelTopUp(customer, firstRef);
        TopUpOutcome second = service.requestTopUp(vaTopUp(customer, AMOUNT));

        PaymentTransaction storedFirst = paymentTransactionRepository.findByReferenceNumber(firstRef).orElseThrow();
        assertAll(
            () -> assertEquals(0, VA_FEE.compareTo(storedFirst.adminFee())),
            () -> assertEquals(TopUpLimitExceededException.PENDING_TOP_UP_COUNT, blocked.code()),
            () -> assertEquals(firstRef, blocked.referenceNumber()),
            () -> assertEquals(TransactionStatus.CANCELLED, cancelled.transaction().status()),
            () -> assertEquals(TransactionStatus.CANCELLED, storedFirst.status()),
            () -> assertEquals(TransactionStatus.PENDING, second.transaction().status())
        );
    }

    @Test
    void aTopUpTheGatewayRefusedHoldsNoRoom() {
        String customer = principal();
        AtomicBoolean refuse = new AtomicBoolean(true);
        TopUpService service = topUps(
            new ScriptedGateway(
                request -> refuse.getAndSet(false) ? refusedCharge() : accepted(request),
                reference -> null
            )
        );

        assertThrows(GatewayRefusedException.class, () -> service.requestTopUp(vaTopUp(customer, LIMIT)));
        TopUpOutcome next = service.requestTopUp(vaTopUp(customer, LIMIT));

        assertEquals(TransactionStatus.PENDING, next.transaction().status());
    }

    @Test
    void aSettledTopUpCountsOnceInTheBalanceAndNoLongerAsAwaitingPayment() {
        String customer = principal();
        BigDecimal first = new BigDecimal("1500000");
        TopUpService service = topUps(
            new ScriptedGateway(TopUpLedgerIntegrationTest::accepted, reference -> settled(reference, first.add(VA_FEE)))
        );
        service.settle(service.requestTopUp(vaTopUp(customer, first)).transaction().referenceNumber());

        assertThrows(
            TopUpLimitExceededException.class,
            () -> service.requestTopUp(vaTopUp(customer, new BigDecimal("500001")))
        );
        TopUpOutcome fits = service.requestTopUp(vaTopUp(customer, new BigDecimal("500000")));

        assertAll(
            () -> assertEquals(0, first.compareTo(balanceOf(customer))),
            () -> assertEquals(TransactionStatus.PENDING, fits.transaction().status())
        );
    }

    @Test
    void aLostNotificationIsReachedWhileOlderAbandonedTopUpsStillFillTheBatch() {
        String customer = principal();
        List<String> abandoned = List.of(
            pendingTopUpCreatedAt(customer, Instant.parse("2000-01-01T00:00:01Z")),
            pendingTopUpCreatedAt(customer, Instant.parse("2000-01-01T00:00:02Z")),
            pendingTopUpCreatedAt(customer, Instant.parse("2000-01-01T00:00:03Z"))
        );
        String lost = pendingTopUpCreatedAt(customer, Instant.parse("2000-01-01T00:00:10Z"));
        TopUpService service = topUps(
            new ScriptedGateway(
                request -> null,
                reference -> reference.equals(lost) ? settled(reference, AMOUNT) : stillPending(reference)
            )
        );

        service.reconcilePendingTopUps(Duration.ZERO, abandoned.size(), Duration.ofHours(1));
        service.reconcilePendingTopUps(Duration.ZERO, abandoned.size(), Duration.ofHours(1));

        assertAll(
            () -> assertEquals(
                TransactionStatus.SUCCESS,
                paymentTransactionRepository.findByReferenceNumber(lost).orElseThrow().status(),
                "two sweeps of " + abandoned.size() + " asked only the older abandoned top-ups"
            ),
            () -> assertEquals(0, AMOUNT.compareTo(balanceOf(customer))),
            () -> assertTrue(
                abandoned.stream()
                    .map(reference -> jpaRepository.findByReferenceNumber(reference).orElseThrow())
                    .allMatch(row -> row.getStatus() == TransactionStatus.PENDING && row.getLastCheckedAt() != null),
                "an abandoned top-up was concluded or never recorded as checked"
            )
        );
    }

    private TopUpService topUps(PaymentGatewayPort gateway) {
        return topUpsWithPendingLimit(1, customerWalletRepository, gateway);
    }

    private TopUpService topUpsWithPendingLimit(
        int maxPending,
        CustomerWalletRepositoryPort customerWallets,
        PaymentGatewayPort gateway
    ) {
        return new TopUpService(
            paymentTransactionRepository,
            customerWallets,
            gateway,
            transactionRunner,
            advisoryLock,
            new TopUpLimits(
                new BigDecimal("1000"),
                new BigDecimal("20000"),
                LIMIT,
                LIMIT,
                VA_FEE.stripTrailingZeros(),
                70,
                maxPending,
                120,
                15
            ),
            alarms::add
        );
    }

    private EscrowService escrow() {
        return new EscrowService(
            escrowRepository,
            customerWalletRepository,
            merchantWalletRepository,
            driverWalletRepository,
            suspenseWalletRepository,
            paymentTransactionRepository,
            idempotencyRepository,
            transactionRunner,
            advisoryLock
        );
    }

    private static CreateEscrowHoldCommand heldWithoutADriver(String order, String customer, BigDecimal total) {
        String merchant = "ledger-merchant-" + UUID.randomUUID();
        BigDecimal shipping = new BigDecimal("20000.00");
        BigDecimal merchantAmount = total.subtract(shipping);
        return new CreateEscrowHoldCommand(
            order,
            customer,
            merchant,
            null,
            total,
            merchantAmount,
            shipping,
            "hold:" + order,
            EscrowRequestFingerprint.forCreateHold(order, customer, merchant, null, total, merchantAmount, shipping)
        );
    }

    private String pendingTopUp(String principalId, BigDecimal amount) {
        String reference = "TOPUP-LEDGER-" + UUID.randomUUID();
        transactionRunner.inNewTransaction(
            () -> paymentTransactionRepository.save(
                PaymentTransaction.pendingTopUp(
                    reference,
                    principalId,
                    "ledger:" + UUID.randomUUID(),
                    PaymentMethod.MIDTRANS_VA,
                    VirtualAccountBank.BCA,
                    amount
                )
                    .withGatewayResponse("midtrans-" + reference, "{\"transaction_status\":\"pending\"}")
            )
        );
        return reference;
    }

    private String pendingTopUpCreatedAt(String principalId, Instant createdAt) {
        String reference = "TOPUP-LEDGER-" + UUID.randomUUID();
        transactionRunner.inNewTransaction(
            () -> paymentTransactionRepository.save(
                new PaymentTransaction(
                    null,
                    reference,
                    "midtrans-" + reference,
                    principalId,
                    PaymentTransaction.TransactionType.TOPUP,
                    PaymentMethod.MIDTRANS_VA,
                    AMOUNT,
                    BigDecimal.ZERO,
                    TransactionStatus.PENDING,
                    "{\"transaction_status\":\"pending\"}",
                    createdAt,
                    "ledger:" + UUID.randomUUID(),
                    VirtualAccountBank.BCA,
                    null
                )
            )
        );
        return reference;
    }

    private void seedCustomer(String principalId, BigDecimal balance) {
        transactionRunner.inNewTransaction(
            () -> customerWalletRepository.save(CustomerWallet.createInitial(principalId).topUp(balance))
        );
    }

    private BigDecimal balanceOf(String principalId) {
        return customerWalletRepository.findByCustomerPrincipalId(principalId).orElseThrow().balance();
    }

    private static TopUpCommand vaTopUp(String customer, BigDecimal amount) {
        return new TopUpCommand(
            customer,
            "ledger:" + UUID.randomUUID(),
            amount,
            PaymentMethod.MIDTRANS_VA,
            VirtualAccountBank.BCA
        );
    }

    private static GatewayCharge accepted(GatewayChargeRequest request) {
        return new GatewayCharge(
            GatewayChargeOutcome.ACCEPTED,
            "midtrans-" + request.referenceNumber(),
            new PaymentInstructions(VirtualAccountBank.BCA, "8800123", null, null),
            "{\"status_code\":\"201\",\"transaction_status\":\"pending\"}",
            null
        );
    }

    private static GatewayStatus settled(String reference, BigDecimal amount) {
        return new GatewayStatus(
            GatewaySettlement.SETTLED,
            amount,
            "midtrans-" + reference,
            "{\"transaction_status\":\"settlement\"}",
            null
        );
    }

    private static GatewayCharge refusedCharge() {
        return new GatewayCharge(
            GatewayChargeOutcome.REFUSED,
            null,
            PaymentInstructions.none(),
            "{\"status_code\":\"400\"}",
            "the gateway refused the charge"
        );
    }

    private static GatewayStatus concluded(GatewaySettlement settlement) {
        return new GatewayStatus(settlement, null, null, "{\"transaction_status\":\"concluded\"}", null);
    }

    private static GatewayStatus stillPending(String reference) {
        return new GatewayStatus(
            GatewaySettlement.PENDING,
            null,
            "midtrans-" + reference,
            "{\"transaction_status\":\"pending\"}",
            null
        );
    }

    private static String principal() {
        return "ledger-" + UUID.randomUUID();
    }
}
