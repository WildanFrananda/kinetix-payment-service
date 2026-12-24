package com.kinetix.payment.api.lifecycle;

import com.kinetix.payment.api.dto.TopUpPolicyResponse;
import com.kinetix.payment.api.dto.TopUpRequest;
import com.kinetix.payment.api.dto.TopUpResponse;
import com.kinetix.payment.api.dto.WalletResponse;
import com.kinetix.payment.api.security.RateLimitedKeys;
import com.kinetix.payment.domain.port.CustomerWalletRepositoryPort;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
@Profile("!migrate")
public class PaymentWarmup {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentWarmup.class);

    private static final String PROBE_PRINCIPAL_ID = "00000000-0000-0000-0000-000000000000";

    private final RateLimitedKeys keys;

    private final JsonMapper json;

    private final CustomerWalletRepositoryPort customerWallets;

    public PaymentWarmup(
        RateLimitedKeys keys,
        JsonMapper json,
        CustomerWalletRepositoryPort customerWallets
    ) {
        this.keys = keys;
        this.json = json;
        this.customerWallets = customerWallets;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        long startedAt = System.nanoTime();
        int jwksKeys = warmJwks();
        boolean jsonWarmed = warmJson();
        boolean dbWarmed = warmDatabase();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        LOG.info(
            "startup warmup completed in {}ms (jwks_keys={}, json_warmed={}, db_warmed={})",
            elapsedMs,
            jwksKeys,
            jsonWarmed,
            dbWarmed
        );
    }

    private int warmJwks() {
        try {
            return keys.prefetch();
        } catch (Exception failure) {
            LOG.warn(
                "startup JWKS warmup skipped; identity unreachable ({}): {}",
                failure.getClass().getSimpleName(),
                failure.getMessage()
            );
            return 0;
        }
    }

    private boolean warmJson() {
        try {
            json.writerFor(WalletResponse.class);
            json.writerFor(TopUpResponse.class);
            json.writerFor(TopUpPolicyResponse.class);
            json.readerFor(TopUpRequest.class);
            return true;
        } catch (Exception failure) {
            LOG.warn("startup JSON warmup skipped: {}", failure.getMessage());
            return false;
        }
    }

    private boolean warmDatabase() {
        try {
            customerWallets.findByCustomerPrincipalId(PROBE_PRINCIPAL_ID);
            return true;
        } catch (Exception failure) {
            LOG.warn(
                "startup database warmup skipped ({}): {}",
                failure.getClass().getSimpleName(),
                failure.getMessage()
            );
            return false;
        }
    }
}
