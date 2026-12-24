package com.kinetix.payment.api.lifecycle;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kinetix.payment.api.config.JsonConfiguration;
import com.kinetix.payment.api.security.RateLimitedKeys;
import com.kinetix.payment.domain.port.CustomerWalletRepositoryPort;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

class PaymentWarmupTest {
    private final ListAppender<ILoggingEvent> captured = new ListAppender<>();

    private final JsonMapper json = new JsonConfiguration().jsonMapper();

    private Logger logger;

    private HttpServer identity;

    @BeforeEach
    void captureLogs() {
        logger = (Logger) LoggerFactory.getLogger(PaymentWarmup.class);
        captured.start();
        logger.addAppender(captured);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(captured);
        captured.stop();
        if (identity != null) {
            identity.stop(0);
        }
    }

    @Test
    void prefetchesJwksAndWarmsWalletQueryPathOnStartup() throws Exception {
        RSAKey key = new RSAKeyGenerator(2048).keyID("warmup-k1").generate();
        byte[] jwks = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        AtomicInteger fetches = new AtomicInteger();

        identity = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        identity.createContext("/.well-known/jwks.json", exchange -> {
            fetches.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, jwks.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(jwks);
            }
        });
        identity.start();

        RateLimitedKeys keys = RateLimitedKeys.fetchedFrom(
            "http://127.0.0.1:" + identity.getAddress().getPort() + "/.well-known/jwks.json"
        );
        CustomerWalletRepositoryPort wallets = mock(CustomerWalletRepositoryPort.class);
        when(wallets.findByCustomerPrincipalId(anyString())).thenReturn(Optional.empty());

        new PaymentWarmup(keys, json, wallets).warmUp();

        assertEquals(1, fetches.get());
        verify(wallets).findByCustomerPrincipalId(anyString());
        assertTrue(
            captured.list.stream().anyMatch(
                event -> event.getLevel() == Level.INFO
                    && event.getFormattedMessage().contains("jwks_keys=1")
                    && event.getFormattedMessage().contains("json_warmed=true")
                    && event.getFormattedMessage().contains("db_warmed=true")
            )
        );
    }

    @Test
    void neverFailsStartupWhenIdentityOrDatabaseIsTemporarilyUnreachable() throws Exception {
        int unusedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            unusedPort = socket.getLocalPort();
        }
        RateLimitedKeys keys = RateLimitedKeys.fetchedFrom(
            "http://127.0.0.1:" + unusedPort + "/.well-known/jwks.json"
        );
        CustomerWalletRepositoryPort wallets = mock(CustomerWalletRepositoryPort.class);
        when(wallets.findByCustomerPrincipalId(anyString()))
            .thenThrow(new IllegalStateException("database offline"));

        assertDoesNotThrow(() -> new PaymentWarmup(keys, json, wallets).warmUp());

        assertTrue(
            captured.list.stream().anyMatch(
                event -> event.getLevel() == Level.WARN
                    && event.getFormattedMessage().contains("startup JWKS warmup skipped")
            )
        );
        assertTrue(
            captured.list.stream().anyMatch(
                event -> event.getLevel() == Level.WARN
                    && event.getFormattedMessage().contains("startup database warmup skipped")
            )
        );
        assertTrue(
            captured.list.stream().anyMatch(
                event -> event.getLevel() == Level.INFO
                    && event.getFormattedMessage().contains("jwks_keys=0")
                    && event.getFormattedMessage().contains("db_warmed=false")
            )
        );
    }
}
