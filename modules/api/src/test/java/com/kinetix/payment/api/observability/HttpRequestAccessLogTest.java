package com.kinetix.payment.api.observability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class HttpRequestAccessLogTest {
    private static final String REQUEST_ID = "req-wallet-balance-42";

    private final ListAppender<ILoggingEvent> captured = new ListAppender<>();

    private final JsonLogFormatter formatter = new JsonLogFormatter();

    private final ObjectMapper mapper = new ObjectMapper();

    private Logger logger;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        PrometheusMeterRegistry registry = new MetricsConfiguration()
            .prometheusMeterRegistry("kinetix-payment-service", Optional.empty());

        logger = (Logger) LoggerFactory.getLogger(HttpRequestMetricsFilter.class);
        captured.start();
        logger.addAppender(captured);

        mvc = MockMvcBuilders
            .standaloneSetup(
                new ProbeRoutes(),
                new FailingProbeController(),
                new MetricsController(registry)
            )
            .addFilters(new RequestIdFilter(), new HttpRequestMetricsFilter(registry))
            .build();
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(captured);
        captured.stop();
        MDC.clear();
    }

    @Test
    void businessRoutesEmitStructuredAccessLogsWithRequestIdAndCleanMdc() throws Exception {
        mvc.perform(
            get("/api/v1/payment/wallet/customer/balance")
                .header(RequestIdFilter.HEADER, REQUEST_ID)
        ).andExpect(status().isOk());

        assertEquals(1, captured.list.size());
        ILoggingEvent event = captured.list.get(0);
        assertEquals(Level.INFO, event.getLevel());

        JsonNode json = mapper.readTree(formatter.format(event));
        assertEquals(REQUEST_ID, json.get("request_id").asString());
        assertEquals("GET", json.get("http_method").asString());
        assertEquals("/api/v1/payment/wallet/customer/balance", json.get("http_route").asString());
        assertEquals("200", json.get("http_status").asString());
        assertTrue(Long.parseLong(json.get("duration_ms").asString()) >= 0L);

        assertNull(MDC.get("http_method"));
        assertNull(MDC.get("http_route"));
        assertNull(MDC.get("http_status"));
        assertNull(MDC.get("duration_ms"));
    }

    @Test
    void healthyProbesAndMetricsScrapesStaySilent() throws Exception {
        mvc.perform(get("/health")).andExpect(status().isOk());
        mvc.perform(get("/health/ready")).andExpect(status().isOk());
        mvc.perform(get("/metrics")).andExpect(status().isOk());

        assertEquals(0, captured.list.size());
    }

    @Test
    void serverFailuresLogAtWarnWithFiveHundredStatus() {
        assertThrows(
            Exception.class,
            () -> mvc.perform(get("/api/v1/probe/unhandled-failure"))
        );

        assertEquals(1, captured.list.size());
        ILoggingEvent event = captured.list.get(0);
        assertEquals(Level.WARN, event.getLevel());
        assertEquals("500", event.getMDCPropertyMap().get("http_status"));
        assertEquals("/api/v1/probe/unhandled-failure", event.getMDCPropertyMap().get("http_route"));
    }

    @RestController
    static class ProbeRoutes {
        @GetMapping("/api/v1/payment/wallet/customer/balance")
        String balance() {
            return "{}";
        }

        @GetMapping("/health")
        String live() {
            return "{}";
        }

        @GetMapping("/health/ready")
        String ready() {
            return "{}";
        }
    }
}
