package com.kinetix.payment.api.controller;

import com.kinetix.payment.api.dto.TopUpHistoryResponse;
import com.kinetix.payment.api.dto.TopUpPolicyResponse;
import com.kinetix.payment.api.dto.TopUpRequest;
import com.kinetix.payment.api.dto.TopUpResponse;
import com.kinetix.payment.api.dto.WalletResponse;
import com.kinetix.payment.api.security.AccessClaims;
import com.kinetix.payment.api.security.ForbiddenException;
import com.kinetix.payment.application.TopUpCommand;
import com.kinetix.payment.application.TopUpService;
import com.kinetix.payment.application.WalletService;
import com.kinetix.payment.domain.entity.CustomerWallet;
import com.kinetix.payment.domain.entity.DriverWallet;
import com.kinetix.payment.domain.entity.MerchantWallet;
import com.kinetix.payment.domain.entity.PaymentTransaction;
import com.kinetix.payment.domain.exception.InvalidArgumentException;
import jakarta.validation.Valid;
import java.util.Locale;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/payment/wallet")
public class WalletController {
    private final WalletService walletService;
    private final TopUpService topUpService;

    public WalletController(WalletService walletService, TopUpService topUpService) {
        this.walletService = walletService;
        this.topUpService = topUpService;
    }

    @GetMapping("/customer/balance")
    public ResponseEntity<WalletResponse> getCustomerBalance(@AuthenticationPrincipal Jwt jwt) {
        AccessClaims caller = require(jwt, AccessClaims.CUSTOMER);
        CustomerWallet wallet = walletService.findCustomerWallet(caller.principalId())
            .orElseGet(() -> CustomerWallet.createInitial(caller.principalId()));
        return ResponseEntity.ok(WalletResponse.fromCustomer(wallet));
    }

    @GetMapping("/customer/topup/policy")
    public ResponseEntity<TopUpPolicyResponse> getCustomerTopUpPolicy(@AuthenticationPrincipal Jwt jwt) {
        AccessClaims caller = require(jwt, AccessClaims.CUSTOMER);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(TopUpPolicyResponse.from(topUpService.policyFor(caller.principalId())));
    }

    @PostMapping("/customer/topup")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public TopUpResponse topUpCustomer(
        @AuthenticationPrincipal Jwt jwt,
        @RequestHeader("Idempotency-Key") String idempotencyKey,
        @Valid @RequestBody TopUpRequest request
    ) {
        AccessClaims caller = require(jwt, AccessClaims.CUSTOMER);
        return TopUpResponse.from(
            topUpService.requestTopUp(
                new TopUpCommand(
                    caller.principalId(),
                    idempotencyKey,
                    request.amount(),
                    request.paymentMethod(),
                    request.bank()
                )
            )
        );
    }

    @GetMapping("/customer/topups")
    public ResponseEntity<TopUpHistoryResponse> listCustomerTopUps(
        @AuthenticationPrincipal Jwt jwt,
        @RequestParam(defaultValue = "1") int page,
        @RequestParam(defaultValue = "20") int pageSize,
        @RequestParam(required = false) String status
    ) {
        AccessClaims caller = require(jwt, AccessClaims.CUSTOMER);
        PaymentTransaction.TransactionStatus parsedStatus = parseStatus(status);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(
                TopUpHistoryResponse.from(
                    topUpService.listTopUps(caller.principalId(), parsedStatus, page, pageSize)
                )
            );
    }

    @GetMapping("/customer/topup/{referenceNumber}")
    public TopUpResponse getCustomerTopUp(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable String referenceNumber
    ) {
        AccessClaims caller = require(jwt, AccessClaims.CUSTOMER);
        return TopUpResponse.from(topUpService.findTopUp(caller.principalId(), referenceNumber));
    }

    @PostMapping("/customer/topup/{referenceNumber}/cancel")
    public TopUpResponse cancelCustomerTopUp(
        @AuthenticationPrincipal Jwt jwt,
        @PathVariable String referenceNumber
    ) {
        AccessClaims caller = require(jwt, AccessClaims.CUSTOMER);
        return TopUpResponse.from(topUpService.cancelTopUp(caller.principalId(), referenceNumber));
    }

    @GetMapping("/merchant/balance")
    public ResponseEntity<WalletResponse> getMerchantBalance(@AuthenticationPrincipal Jwt jwt) {
        AccessClaims caller = require(jwt, AccessClaims.SELLER);
        MerchantWallet wallet = walletService.findMerchantWallet(caller.principalId())
            .orElseGet(() -> MerchantWallet.createInitial(caller.principalId()));
        return ResponseEntity.ok(WalletResponse.fromMerchant(wallet));
    }

    @GetMapping("/driver/balance")
    public ResponseEntity<WalletResponse> getDriverBalance(@AuthenticationPrincipal Jwt jwt) {
        AccessClaims caller = require(jwt, AccessClaims.COURIER);
        DriverWallet wallet = walletService.findDriverWallet(caller.principalId())
            .orElseGet(() -> DriverWallet.createInitial(caller.principalId()));
        return ResponseEntity.ok(WalletResponse.fromDriver(wallet));
    }

    private AccessClaims require(Jwt jwt, String role) {
        AccessClaims caller = AccessClaims.of(jwt);
        if (!caller.holds(role)) {
            throw new ForbiddenException(
                "an account whose role is " + caller.role() + " holds no " + role + " wallet"
            );
        }

        return caller;
    }

    private static PaymentTransaction.TransactionStatus parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }

        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (PaymentTransaction.TransactionStatus candidate : PaymentTransaction.TransactionStatus.values()) {
            if (candidate.name().equals(normalized)) {
                return candidate;
            }
        }

        throw new InvalidArgumentException("unknown top-up status: " + raw.trim());
    }
}
