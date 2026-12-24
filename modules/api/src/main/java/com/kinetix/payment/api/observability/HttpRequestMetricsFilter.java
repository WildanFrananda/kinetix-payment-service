package com.kinetix.payment.api.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class HttpRequestMetricsFilter extends OncePerRequestFilter {
    private static final Logger LOG = LoggerFactory.getLogger(HttpRequestMetricsFilter.class);

    private static final long SLOW_REQUEST_MS = 1_000L;

    private static final String REQUESTS = "kinetix.http.requests";

    private static final String REQUESTS_HELP =
        "HTTP requests this service has answered, by route and status.";

    private static final String DURATION = "kinetix.http.request.duration";

    private static final Duration[] BUCKETS = {
        Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
        Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500),
        Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(10)
    };

    private static final Set<String> METHODS = Set.of(
        "GET",
        "HEAD",
        "POST",
        "PUT",
        "PATCH",
        "DELETE",
        "OPTIONS",
        "TRACE",
        "CONNECT"
    );

    private static final String NO_ROUTE = "UNKNOWN";

    private final MeterRegistry registry;

    public HttpRequestMetricsFilter(MeterRegistry registry) {
        this.registry = registry;
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request,
        HttpServletResponse response,
        FilterChain chain
    ) throws ServletException, IOException {
        long startedAt = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } catch (Throwable failure) {
            record(request, System.nanoTime() - startedAt, statusAfterFailure(response));
            throw failure;
        }

        record(request, System.nanoTime() - startedAt, response.getStatus());
    }

    private static int statusAfterFailure(HttpServletResponse response) {
        return response.isCommitted()
            ? response.getStatus()
            : HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
    }

    private void record(HttpServletRequest request, long elapsed, int status) {
        String method = methodOf(request);
        String route = routeOf(request);

        duration(registry, method, route).record(elapsed, TimeUnit.NANOSECONDS);
        requests(registry, method, route, Integer.toString(status)).increment();

        logRequest(request, method, route, status, TimeUnit.NANOSECONDS.toMillis(elapsed));
    }

    private static void logRequest(
        HttpServletRequest request,
        String method,
        String route,
        int status,
        long durationMs
    ) {
        String loggedRoute = loggedRouteOf(request, route);
        if (isSilentProbe(loggedRoute, status, durationMs)) {
            return;
        }

        try (
            MDC.MDCCloseable ignoredMethod = MDC.putCloseable("http_method", method);
            MDC.MDCCloseable ignoredRoute = MDC.putCloseable("http_route", loggedRoute);
            MDC.MDCCloseable ignoredStatus = MDC.putCloseable("http_status", Integer.toString(status));
            MDC.MDCCloseable ignoredDuration = MDC.putCloseable("duration_ms", Long.toString(durationMs))
        ) {
            if (status >= HttpServletResponse.SC_INTERNAL_SERVER_ERROR || durationMs >= SLOW_REQUEST_MS) {
                LOG.warn("HTTP {} {} -> {} ({}ms)", method, loggedRoute, status, durationMs);
            } else {
                LOG.info("HTTP {} {} -> {} ({}ms)", method, loggedRoute, status, durationMs);
            }
        }
    }

    private static boolean isSilentProbe(String loggedRoute, int status, long durationMs) {
        if (status >= HttpServletResponse.SC_INTERNAL_SERVER_ERROR || durationMs >= SLOW_REQUEST_MS) {
            return false;
        }
        return "/health".equals(loggedRoute)
            || "/health/ready".equals(loggedRoute)
            || "/metrics".equals(loggedRoute);
    }

    private static String loggedRouteOf(HttpServletRequest request, String route) {
        if (!NO_ROUTE.equals(route)) {
            return route;
        }
        String uri = request.getRequestURI();
        if (uri == null || uri.isBlank()) {
            return NO_ROUTE;
        }
        return uri.replace('\r', ' ').replace('\n', ' ');
    }

    static Timer duration(MeterRegistry registry, String method, String route) {
        return Timer.builder(DURATION)
            .description("How long this service took to answer an HTTP request.")
            .serviceLevelObjectives(BUCKETS)
            .tag("method", method)
            .tag("route", route)
            .register(registry);
    }

    static Counter requests(MeterRegistry registry, String method, String route, String status) {
        return Counter.builder(REQUESTS)
            .description(REQUESTS_HELP)
            .tag("method", method)
            .tag("route", route)
            .tag("status", status)
            .register(registry);
    }

    private static String methodOf(HttpServletRequest request) {
        String method = request.getMethod();
        return method != null && METHODS.contains(method) ? method : NO_ROUTE;
    }

    private static String routeOf(HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return pattern == null ? NO_ROUTE : pattern.toString();
    }
}
