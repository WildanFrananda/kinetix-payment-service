package com.kinetix.payment.api.controller;

import com.kinetix.payment.api.config.GlobalExceptionHandler;
import com.kinetix.payment.application.TopUpCommand;
import com.kinetix.payment.application.TopUpLimits;
import com.kinetix.payment.application.TopUpOutcome;
import com.kinetix.payment.application.TopUpPolicySnapshot;
import com.kinetix.payment.application.TopUpService;
import com.kinetix.payment.application.WalletService;
import com.kinetix.payment.domain.entity.PaymentTransaction;
import com.kinetix.payment.domain.entity.PaymentTransaction.PaymentMethod;
import com.kinetix.payment.domain.entity.PaymentTransaction.TransactionStatus;
import com.kinetix.payment.domain.entity.TopUpHistoryPage;
import com.kinetix.payment.domain.exception.GatewayRefusedException;
import com.kinetix.payment.domain.exception.GatewayUnavailableException;
import com.kinetix.payment.domain.exception.TopUpLimitExceededException;
import com.kinetix.payment.domain.exception.TopUpNotCancellableException;
import com.kinetix.payment.domain.exception.TopUpNotFoundException;
import com.kinetix.payment.domain.gateway.PaymentInstructions;
import com.kinetix.payment.domain.gateway.VirtualAccountBank;
import java.math.BigDecimal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WalletControllerTopUpTest {
    private static final String CUSTOMER = "9f1d4a3e-1c62-4d0a-9a7b-2f5c8e0b41d7";
    private static final String TOP_UP = "/api/v1/payment/wallet/customer/topup";
    private static final String BODY = "{\"amount\": 50000, \"paymentMethod\": \"MIDTRANS_VA\", \"bank\": \"BCA\"}";

    private WalletService walletService;
    private TopUpService topUpService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        walletService = mock(WalletService.class);
        topUpService = mock(TopUpService.class);
        mvc = MockMvcBuilders.standaloneSetup(new WalletController(walletService, topUpService))
            .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();
        signInAs("customer");
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void aTopUpAnswersAcceptedWithHowToPayAndChangesNoBalance() throws Exception {
        when(topUpService.requestTopUp(any())).thenReturn(
            new TopUpOutcome(
                pending(),
                new PaymentInstructions(VirtualAccountBank.BCA, "91019021579", null, null),
                false
            )
        );

        mvc.perform(topUp("k-1"))
            .andExpect(status().isAccepted())
            .andExpect(jsonPath("$.referenceNumber").value("TOPUP-1"))
            .andExpect(jsonPath("$.status").value("PENDING"))
            .andExpect(jsonPath("$.amount").value(50000))
            .andExpect(jsonPath("$.adminFee").value(4500))
            .andExpect(jsonPath("$.totalAmount").value(54500))
            .andExpect(jsonPath("$.instructions.virtualAccountNumber").value("91019021579"));

        verifyNoInteractions(walletService);
    }

    @Test
    void theWalletIsTheTokensAndTheKeyIsTheHeaders() throws Exception {
        when(
            topUpService.requestTopUp(any())
        ).thenReturn(
            new TopUpOutcome(pending(), PaymentInstructions.none(), false)
        );

        mvc.perform(topUp("k-2")).andExpect(status().isAccepted());

        ArgumentCaptor<TopUpCommand> command = ArgumentCaptor.forClass(TopUpCommand.class);
        verify(topUpService).requestTopUp(command.capture());
        assertEquals(CUSTOMER, command.getValue().customerPrincipalId());
        assertEquals("k-2", command.getValue().idempotencyKey());
    }

    @Test
    void aTopUpWithoutAnIdempotencyKeyChargesNothing() throws Exception {
        mvc.perform(post(TOP_UP).contentType(MediaType.APPLICATION_JSON).content(BODY))
            .andExpect(status().isBadRequest());

        verifyNoInteractions(topUpService);
    }

    @Test
    void onlyACustomerMayTopUp() throws Exception {
        signInAs("seller");

        mvc.perform(topUp("k-3")).andExpect(status().isForbidden());

        verifyNoInteractions(topUpService);
    }

    @Test
    void aGatewayThatGaveNoDefiniteAnswerIs503WithTheReferenceToAskAboutLater() throws Exception {
        when(topUpService.requestTopUp(any())).thenThrow(new GatewayUnavailableException("TOPUP-9", "no answer"));

        mvc.perform(topUp("k-4"))
            .andExpect(status().isServiceUnavailable())
            .andExpect(jsonPath("$.referenceNumber").value("TOPUP-9"));
    }

    @Test
    void aGatewayRefusalIs502() throws Exception {
        when(topUpService.requestTopUp(any())).thenThrow(new GatewayRefusedException("TOPUP-8", "refused"));

        mvc.perform(topUp("k-5")).andExpect(status().isBadGateway());
    }

    @Test
    void policyEndpointReturnsServerDrivenMethodLimitsAndNoStoreCacheHeader() throws Exception {
        TopUpLimits limits = new TopUpLimits(
            new BigDecimal("1000"),
            new BigDecimal("20000"),
            new BigDecimal("2000000"),
            new BigDecimal("2000000"),
            new BigDecimal("4500"),
            70,
            1,
            120,
            15
        );
        when(topUpService.policyFor(CUSTOMER)).thenReturn(new TopUpPolicySnapshot(limits, 1L, "TOPUP-1"));

        mvc.perform(get(TOP_UP + "/policy"))
            .andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.currency").value("IDR"))
            .andExpect(jsonPath("$.maximumAmount").value(2000000))
            .andExpect(jsonPath("$.maximumPendingCount").value(1))
            .andExpect(jsonPath("$.activePendingCount").value(1))
            .andExpect(jsonPath("$.activePendingReferenceNumber").value("TOPUP-1"))
            .andExpect(jsonPath("$.methods.MIDTRANS_VA.minimumAmount").value(20000))
            .andExpect(jsonPath("$.methods.MIDTRANS_VA.adminFeeType").value("FLAT"))
            .andExpect(jsonPath("$.methods.MIDTRANS_VA.adminFeeAmount").value(4500))
            .andExpect(jsonPath("$.methods.MIDTRANS_VA.expiryMinutes").value(120))
            .andExpect(jsonPath("$.methods.MIDTRANS_QRIS.minimumAmount").value(1000))
            .andExpect(jsonPath("$.methods.MIDTRANS_QRIS.adminFeeType").value("PERCENTAGE_BPS_CEIL"))
            .andExpect(jsonPath("$.methods.MIDTRANS_QRIS.adminFeeBps").value(70))
            .andExpect(jsonPath("$.methods.MIDTRANS_QRIS.expiryMinutes").value(15));
    }

    @Test
    void pendingLimitRefusalIncludesActiveReferenceNumber() throws Exception {
        when(topUpService.requestTopUp(any())).thenThrow(
            new TopUpLimitExceededException(
                TopUpLimitExceededException.PENDING_TOP_UP_COUNT,
                BigDecimal.ONE,
                "TOPUP-active-1",
                "you already have a top-up awaiting payment"
            )
        );

        mvc.perform(topUp("k-6"))
            .andExpect(status().isUnprocessableContent())
            .andExpect(jsonPath("$.code").value("PENDING_TOP_UP_LIMIT_EXCEEDED"))
            .andExpect(jsonPath("$.limit").value("1"))
            .andExpect(jsonPath("$.referenceNumber").value("TOPUP-active-1"));
    }

    @Test
    void positiveAmountBelowMinimumReachesServiceAndAnswers422() throws Exception {
        when(topUpService.requestTopUp(any())).thenThrow(
            new TopUpLimitExceededException(
                TopUpLimitExceededException.TOP_UP_AMOUNT_BELOW_MINIMUM,
                new BigDecimal("20000"),
                "the minimum virtual-account top-up is IDR 20,000"
            )
        );

        mvc.perform(
            post(TOP_UP)
                .header("Idempotency-Key", "k-min")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": 500, \"paymentMethod\": \"MIDTRANS_VA\", \"bank\": \"BCA\"}")
        )
            .andExpect(status().isUnprocessableContent())
            .andExpect(jsonPath("$.code").value("TOP_UP_AMOUNT_BELOW_MINIMUM"))
            .andExpect(jsonPath("$.limit").value("20000"));
    }

    @Test
    void cancelEndpointReturnsCancelledTopUpAndMapsNotCancellableTo409() throws Exception {
        PaymentTransaction cancelled = pending().concludedAs(TransactionStatus.CANCELLED, "mid-1", "{}");
        when(topUpService.cancelTopUp(CUSTOMER, "TOPUP-1"))
            .thenReturn(new TopUpOutcome(cancelled, PaymentInstructions.none(), false));

        mvc.perform(post(TOP_UP + "/TOPUP-1/cancel"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.referenceNumber").value("TOPUP-1"))
            .andExpect(jsonPath("$.status").value("CANCELLED"))
            .andExpect(jsonPath("$.adminFee").value(4500))
            .andExpect(jsonPath("$.totalAmount").value(54500));

        when(topUpService.cancelTopUp(CUSTOMER, "TOPUP-2")).thenThrow(
            new TopUpNotCancellableException("TOPUP-2", TransactionStatus.SUCCESS, "already settled")
        );

        mvc.perform(post(TOP_UP + "/TOPUP-2/cancel"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("TOP_UP_NOT_CANCELLABLE"))
            .andExpect(jsonPath("$.referenceNumber").value("TOPUP-2"))
            .andExpect(jsonPath("$.status").value("SUCCESS"));

        when(topUpService.cancelTopUp(CUSTOMER, "TOPUP-404"))
            .thenThrow(new TopUpNotFoundException("not found"));

        mvc.perform(post(TOP_UP + "/TOPUP-404/cancel"))
            .andExpect(status().isNotFound());
    }

    @Test
    void historyEndpointReturnsPaginatedTopUpsWithNoStoreHeaderAndValidatesStatus() throws Exception {
        PaymentTransaction settled = pending().concludedAs(TransactionStatus.SUCCESS, "mid-9", "{}");
        when(topUpService.listTopUps(CUSTOMER, TransactionStatus.SUCCESS, 2, 10))
            .thenReturn(new TopUpHistoryPage(java.util.List.of(settled), 2, 10, 11));

        mvc.perform(get("/api/v1/payment/wallet/customer/topups?page=2&pageSize=10&status=success"))
            .andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.page").value(2))
            .andExpect(jsonPath("$.pageSize").value(10))
            .andExpect(jsonPath("$.totalCount").value(11))
            .andExpect(jsonPath("$.items[0].referenceNumber").value("TOPUP-1"))
            .andExpect(jsonPath("$.items[0].status").value("SUCCESS"))
            .andExpect(jsonPath("$.items[0].amount").value(50000))
            .andExpect(jsonPath("$.items[0].adminFee").value(4500))
            .andExpect(jsonPath("$.items[0].totalAmount").value(54500))
            .andExpect(jsonPath("$.items[0].paymentMethod").value("MIDTRANS_VA"))
            .andExpect(jsonPath("$.items[0].bank").value("BCA"))
            .andExpect(jsonPath("$.items[0].createdAt").isNotEmpty());

        mvc.perform(get("/api/v1/payment/wallet/customer/topups?status=bogus"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("unknown top-up status: bogus"));

        signInAs("seller");
        mvc.perform(get("/api/v1/payment/wallet/customer/topups"))
            .andExpect(status().isForbidden());
    }

    private static MockHttpServletRequestBuilder topUp(String idempotencyKey) {
        return post(TOP_UP)
            .header("Idempotency-Key", idempotencyKey)
            .contentType(MediaType.APPLICATION_JSON)
            .content(BODY);
    }

    private static PaymentTransaction pending() {
        return PaymentTransaction.pendingTopUp(
            "TOPUP-1",
            CUSTOMER,
            "k-1",
            PaymentMethod.MIDTRANS_VA,
            VirtualAccountBank.BCA,
            new BigDecimal("50000"),
            new BigDecimal("4500")
        )
            .withGatewayResponse("mid-1", "{}");
    }

    private static void signInAs(String role) {
        Jwt jwt = Jwt.withTokenValue("token")
            .header("alg", "RS256")
            .subject(CUSTOMER)
            .claim("email", "customer@kinetix.test")
            .claim("role", role)
            .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }
}
