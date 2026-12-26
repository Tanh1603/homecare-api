package com.homecare.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("resilience")
class GatewayCircuitBreakerTest {

    private static HttpServer providerUpstream;
    private static HttpServer householdUpstream;
    private static final AtomicInteger providerStatus = new AtomicInteger(503);
    private static final AtomicInteger providerDelayMs = new AtomicInteger(0);

    @LocalServerPort
    private int port;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @Autowired
    private GatewayProperties gatewayProperties;

    private final HttpClient client = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void registerUpstreams(DynamicPropertyRegistry registry) throws IOException {
        providerUpstream = HttpServer.create(new InetSocketAddress(0), 0);
        providerUpstream.setExecutor(Executors.newCachedThreadPool());
        providerUpstream.createContext("/", exchange -> {
            int delay = providerDelayMs.get();
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            int code = providerStatus.get();
            byte[] body = ("{\"success\":" + (code == 200) + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        providerUpstream.start();

        householdUpstream = HttpServer.create(new InetSocketAddress(0), 0);
        householdUpstream.createContext("/", exchange -> {
            byte[] body = "{\"success\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        householdUpstream.start();

        registry.add("PROVIDER_URL", () -> "http://127.0.0.1:" + providerUpstream.getAddress().getPort());
        registry.add("COMMERCE_URL", () -> "http://127.0.0.1:" + householdUpstream.getAddress().getPort());
        registry.add("SUPABASE_JWT_ISSUER", () -> "https://example.supabase.co/auth/v1");
        registry.add("SUPABASE_JWT_AUDIENCE", () -> "authenticated");
        registry.add("RESILIENCE_CB_SLIDING_WINDOW_SIZE", () -> "4");
        registry.add("RESILIENCE_CB_MIN_CALLS", () -> "4");
        registry.add("RESILIENCE_CB_FAILURE_RATE_THRESHOLD", () -> "50");
        registry.add("RESILIENCE_CB_WAIT_OPEN", () -> "300ms");
        registry.add("RESILIENCE_CB_HALF_OPEN_CALLS", () -> "2");
    }

    @AfterAll
    static void stopUpstreams() {
        if (providerUpstream != null) providerUpstream.stop(0);
        if (householdUpstream != null) householdUpstream.stop(0);
    }

    @Test
    void circuitOpensOnDownstream503PreservesCommerceAndAiAndRecoversToClosed() throws Exception {
        providerDelayMs.set(0);
        // Verify CircuitBreaker attached to provider-service-route, NOT commerce or ai
        boolean providerHasCb = gatewayProperties.getRoutes().stream()
                .filter(r -> "provider-service-route".equals(r.getId()))
                .flatMap(r -> r.getFilters().stream())
                .anyMatch(f -> "CircuitBreaker".equalsIgnoreCase(f.getName()));
        boolean commerceHasCb = gatewayProperties.getRoutes().stream()
                .filter(r -> "commerce-service-route".equals(r.getId()))
                .flatMap(r -> r.getFilters().stream())
                .anyMatch(f -> "CircuitBreaker".equalsIgnoreCase(f.getName()));
        boolean aiHasCb = gatewayProperties.getRoutes().stream()
                .filter(r -> "ai-service-route".equals(r.getId()))
                .flatMap(r -> r.getFilters().stream())
                .anyMatch(f -> "CircuitBreaker".equalsIgnoreCase(f.getName()));
        assertTrue(providerHasCb, "provider-service-route must have CircuitBreaker under resilience profile");
        assertFalse(commerceHasCb, "commerce-service-route must stay excluded to preserve payment semantics");
        assertFalse(aiHasCb, "ai-service-route must stay excluded to preserve SSE streaming");

        // 1. Downstream 503 x4 -> CLOSED -> OPEN
        providerStatus.set(503);
        for (int i = 0; i < 4; i++) {
            HttpResponse<String> r = get("/api/v1/service-categories");
            assertTrue(r.statusCode() >= 500, "Expected 5xx when downstream returns 503, got " + r.statusCode());
        }
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("provider-service-route");
        assertEquals(CircuitBreaker.State.OPEN, cb.getState(), "Circuit must open after 4/4 503 responses");

        // 2. While provider circuit is OPEN, unrelated route (commerce GET /api/v1/products) stays 200 OK
        assertEquals(200, get("/api/v1/products").statusCode());

        // 3. Downstream recovers -> wait >300ms -> HALF_OPEN -> 2 successful calls -> CLOSED
        providerStatus.set(200);
        Thread.sleep(450);
        for (int i = 0; i < 2; i++) {
            HttpResponse<String> r = get("/api/v1/service-categories");
            assertEquals(200, r.statusCode());
        }
        assertEquals(CircuitBreaker.State.CLOSED, cb.getState(), "Circuit must close after healthy half-open probes");
    }

    @Test
    void handlesMoreThanDefault25ConcurrentCallsWithoutBulkhead500() throws Exception {
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("provider-service-route");
        cb.reset();
        providerStatus.set(200);
        providerDelayMs.set(150);
        try {
            int concurrency = 40;
            List<CompletableFuture<HttpResponse<String>>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/service-categories"))
                        .GET()
                        .build();
                futures.add(client.sendAsync(req, HttpResponse.BodyHandlers.ofString()));
            }
            List<Integer> statuses = futures.stream()
                    .map(CompletableFuture::join)
                    .map(HttpResponse::statusCode)
                    .toList();
            long okCount = statuses.stream().filter(s -> s == 200).count();
            assertEquals(concurrency, okCount, "All 40 concurrent calls must succeed without BulkheadFullException 500, got statuses: " + statuses);
        } finally {
            providerDelayMs.set(0);
        }
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
