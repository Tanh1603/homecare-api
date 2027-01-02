package com.homecare.gateway;

import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Mono;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** Real Gateway HTTP forwarding; the upstream is a transport fixture, not Supabase/IdP. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayRoutingTest {
    private static final String SSE_PATH = "/api/v1/ai/conversations/11111111-1111-1111-1111-111111111111/runs/22222222-2222-2222-2222-222222222222/stream";
    private static final AtomicInteger calls = new AtomicInteger();
    private static HttpServer upstream;
    private static KeyPair testRsaKeyPair;
    private static final CountDownLatch sseRelease = new CountDownLatch(1);
    @MockitoBean private ReactiveStringRedisTemplate redisTemplate;
    @Autowired private HttpClientProperties httpClientProperties;
    @LocalServerPort private int port;

    @BeforeEach
    void setUpRedis() {
        when(redisTemplate.hasKey(anyString())).thenReturn(Mono.just(false));
    }

    @DynamicPropertySource
    static void upstream(DynamicPropertyRegistry properties) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        testRsaKeyPair = kpg.generateKeyPair();
        RSAPublicKey rsaPub = (RSAPublicKey) testRsaKeyPair.getPublic();
        String n = b64Url(unsignedBytes(rsaPub.getModulus()));
        String e = b64Url(unsignedBytes(rsaPub.getPublicExponent()));
        String jwksJson = "{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"gw-test-rsa\",\"use\":\"sig\",\"alg\":\"RS256\",\"n\":\""
                + n + "\",\"e\":\"" + e + "\"}]}";

        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/jwks.json", exchange -> {
            byte[] bytes = jwksJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        upstream.createContext(SSE_PATH, exchange -> {
            String cursor = exchange.getRequestHeaders().getFirst("Last-Event-ID");
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var body = exchange.getResponseBody();
            body.write(("id: " + cursor + "\n\n").getBytes(StandardCharsets.UTF_8));
            body.flush();
            try {
                sseRelease.await(5, TimeUnit.SECONDS);
                body.write("event: done\ndata: {}\n\n".getBytes(StandardCharsets.UTF_8));
                body.flush();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        upstream.createContext("/", exchange -> {
            calls.incrementAndGet();
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String result = exchange.getRequestMethod() + " " + exchange.getRequestURI() + " " + requestBody;
            byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("X-Upstream-Fixture", "identity");
            String corrId = exchange.getRequestHeaders().getFirst("X-Correlation-Id");
            if (corrId != null) {
                exchange.getResponseHeaders().add("X-Upstream-Correlation-Id", corrId);
                exchange.getResponseHeaders().add("X-Correlation-Id", corrId);
            }
            String gwSecret = exchange.getRequestHeaders().getFirst("X-Internal-Gateway-Secret");
            if (gwSecret != null) {
                exchange.getResponseHeaders().add("X-Upstream-Gateway-Secret", gwSecret);
            }
            exchange.sendResponseHeaders(202, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        upstream.start();
        String upstreamBase = "http://127.0.0.1:" + upstream.getAddress().getPort();
        properties.add("SERVER_PORT", () -> "0");
        properties.add("SUPABASE_JWKS_URI", () -> upstreamBase + "/jwks.json");
        properties.add("SUPABASE_JWT_ISSUER", () -> "https://issuer.test/auth/v1");
        properties.add("SUPABASE_JWT_AUDIENCE", () -> "authenticated");
        properties.add("IDENTITY_URL", () -> upstreamBase);
        properties.add("HOUSEHOLD_URL", () -> upstreamBase);
        properties.add("PROVIDER_URL", () -> upstreamBase);
        properties.add("BOOKING_URL", () -> upstreamBase);
        properties.add("COMMERCE_URL", () -> upstreamBase);
        properties.add("REVIEW_URL", () -> upstreamBase);
        properties.add("NOTIFICATION_URL", () -> upstreamBase);
        properties.add("AI_URL", () -> upstreamBase);
    }

    @AfterAll static void shutdown() {
        if (upstream != null) upstream.stop(0);
    }

    @Test void forwardsServicesGetWithoutChangingPathOrQuery() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/services?test=1"))
            .GET().build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(202, response.statusCode());
        assertEquals("identity", response.headers().firstValue("X-Upstream-Fixture").orElseThrow());
        assertEquals("GET /api/v1/services?test=1 ", response.body());
        assertTrue(response.headers().firstValue("X-Correlation-Id").isPresent());
        assertEquals(1, response.headers().allValues("X-Correlation-Id").size());
        assertTrue(response.headers().firstValue("X-Upstream-Correlation-Id").isPresent());
    }

    @Test void forwardsGatewaySecretAndStripsSpoofedClientHeader() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/services"))
            .header("X-Internal-Gateway-Secret", "attacker-spoofed-secret")
            .GET().build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(202, response.statusCode());
        assertEquals("homecare-internal-secret-2026", response.headers().firstValue("X-Upstream-Gateway-Secret").orElseThrow());
    }

    @Test void missingBearerStillBlocksProtectedResourceBeforeUpstreamWithJsonEnvelope() throws Exception {
        int before = calls.get();
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/households"))
            .header("X-Correlation-Id", "corr-401-test")
            .GET().build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(401, response.statusCode());
        assertEquals(before, calls.get());
        assertTrue(response.body().contains("\"errorCode\":\"UNAUTHENTICATED\""));
        assertTrue(response.body().contains("\"traceId\":\"corr-401-test\""));
    }

    @Test void blocksInternalRoutesAndAllowsGuestGetAllowlist() throws Exception {
        int before = calls.get();
        var internalReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/internal/v1/offerings/verify"))
            .header("X-Correlation-Id", "corr-internal-block")
            .GET().build();
        var internalResp = HttpClient.newHttpClient().send(internalReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(403, internalResp.statusCode());
        assertEquals(before, calls.get());
        assertTrue(internalResp.body().contains("corr-internal-block"));

        var guestServicesResp = get("/api/v1/services");
        assertEquals(202, guestServicesResp.statusCode());
        assertEquals("GET /api/v1/services ", guestServicesResp.body());

        var guestProductsResp = get("/api/v1/products");
        assertEquals(202, guestProductsResp.statusCode());
        assertEquals("GET /api/v1/products ", guestProductsResp.body());

        var vnpayIpnResp = get("/api/v1/payments/vnpay/ipn?vnp_TxnRef=ord1");
        assertEquals(202, vnpayIpnResp.statusCode());

        var postRequest = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/payments/vnpay/ipn"))
                .POST(HttpRequest.BodyPublishers.ofString("vnp_TxnRef=ord1"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .build();
        var vnpayIpnPostResp = HttpClient.newHttpClient().send(postRequest, HttpResponse.BodyHandlers.ofString());
        assertEquals(202, vnpayIpnPostResp.statusCode());
    }

    @Test void forwardsServiceDocsWithoutServicePrefix() throws Exception {
        for (String serviceName : List.of(
                "household-service",
                "provider-service",
                "booking-service",
                "commerce-service",
                "review-service",
                "notification-service")) {
            var response = get("/" + serviceName + "/v3/api-docs");
            assertEquals(202, response.statusCode(), "Failed forwarding docs for " + serviceName);
            assertEquals("GET /v3/api-docs ", response.body());
            assertEquals("identity", response.headers().firstValue("X-Upstream-Fixture").orElseThrow());
        }
    }

    @Test void swaggerConfigListsAllServicesAndUiIsAccessible() throws Exception {
        var config = get("/v3/api-docs/swagger-config");
        assertEquals(200, config.statusCode());
        assertTrue(config.body().contains("/household-service/v3/api-docs"));
        assertTrue(config.body().contains("/provider-service/v3/api-docs"));
        assertTrue(config.body().contains("/booking-service/v3/api-docs"));
        assertTrue(config.body().contains("/commerce-service/v3/api-docs"));
        assertTrue(config.body().contains("/review-service/v3/api-docs"));
        assertTrue(config.body().contains("/notification-service/v3/api-docs"));
        var redirect = get("/swagger-ui.html");
        assertTrue(redirect.statusCode() >= 300 && redirect.statusCode() < 400);
        var page = get(redirect.headers().firstValue("Location").orElseThrow());
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("Swagger UI"));
    }

    @Test void blocksUnauthenticatedTechnicianSchedulesAndRoutesAdminUsers() throws Exception {
        int before = calls.get();
        var schedResp = get("/api/v1/technicians/44444444-4444-4444-4444-444444444401/schedules");
        assertEquals(401, schedResp.statusCode());
        assertEquals(before, calls.get());

        var adminUsersResp = get("/api/v1/admin/users");
        assertEquals(401, adminUsersResp.statusCode());
        assertEquals(before, calls.get());

        var unauthAiReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/ai/conversations"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        var unauthAiResp = HttpClient.newHttpClient().send(unauthAiReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(401, unauthAiResp.statusCode());
        assertEquals(before, calls.get());
    }

    @Test void protectsCartAndPrivateProviderTechnicianRoutesWhileAllowingPublicReviews() throws Exception {
        int before = calls.get();
        assertEquals(401, get("/api/v1/cart").statusCode());
        assertEquals(401, get("/api/v1/providers/current/public-profile").statusCode());
        assertEquals(401, get("/api/v1/providers/44444444-4444-4444-4444-444444444401/manage-profile").statusCode());
        assertEquals(401, get("/api/v1/technicians/44444444-4444-4444-4444-444444444401/credentials").statusCode());
        assertEquals(401, get("/api/v1/technicians/44444444-4444-4444-4444-444444444401/eligibility").statusCode());
        assertEquals(before, calls.get());

        assertEquals(202, get("/api/v1/providers/44444444-4444-4444-4444-444444444401/service-reviews").statusCode());
        assertEquals(202, get("/api/v1/products/44444444-4444-4444-4444-444444444401/reviews").statusCode());
        assertEquals(202, get("/api/v1/products/compatible?partProductId=44444444-4444-4444-4444-444444444401&deviceType=AC&deviceBrand=Daikin&deviceModel=FTKF").statusCode());

        String token = signTestJwt();
        var cartReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/cart"))
                .header("Authorization", "Bearer " + token)
                .GET().build();
        var cartResp = HttpClient.newHttpClient().send(cartReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(202, cartResp.statusCode());
        assertEquals("GET /api/v1/cart ", cartResp.body());
    }

    @Test void forwardsAuthenticatedAiConversationRoutesWithJwtAndCorrelationId() throws Exception {
        String token = signTestJwt();
        var req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/ai/conversations"))
                .header("Authorization", "Bearer " + token)
                .header("X-Correlation-Id", "corr-ai-gw-1")
                .header("X-Internal-Gateway-Secret", "attacker-spoofed-secret")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        var resp = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(202, resp.statusCode());
        assertEquals("POST /api/v1/ai/conversations ", resp.body());
        assertEquals("corr-ai-gw-1", resp.headers().firstValue("X-Upstream-Correlation-Id").orElseThrow());
        assertEquals("homecare-internal-secret-2026", resp.headers().firstValue("X-Upstream-Gateway-Secret").orElseThrow());
    }

    @Test void forwardsAiSseChunksAndLastEventIdWithoutBuffering() throws Exception {
        String token = signTestJwt();
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + SSE_PATH))
                .header("Authorization", "Bearer " + token)
                .header("Last-Event-ID", "101-2")
                .GET().build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"));
        try (var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            var first = CompletableFuture.supplyAsync(() -> {
                try {
                    return reader.readLine();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            assertEquals("id: 101-2", first.get(2, TimeUnit.SECONDS));
            sseRelease.countDown();
            assertEquals("", reader.readLine());
            assertEquals("event: done", reader.readLine());
        } finally {
            sseRelease.countDown();
        }
    }

    @Test void allowsBrowserSseResumeHeaderInCorsPreflight() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + SSE_PATH))
                .header("Origin", "http://localhost:3000")
                .header("Access-Control-Request-Method", "GET")
                .header("Access-Control-Request-Headers", "authorization,last-event-id")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Access-Control-Allow-Headers")
                .orElse("").toLowerCase().contains("last-event-id"));
    }

    @Test void blocksInvalidClaimsOrgScopeAndNonCustomerOnAiRoutes() throws Exception {
        int before = calls.get();
        String customerToken = signTestJwt();

        var orgScopedReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/ai/conversations"))
                .header("Authorization", "Bearer " + customerToken)
                .header("X-Organization-Id", "11111111-1111-1111-1111-111111111111")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        var orgScopedResp = HttpClient.newHttpClient().send(orgScopedReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(403, orgScopedResp.statusCode());
        assertEquals(before, calls.get());

        String orgOnlyToken = signTestJwt("org-1", "https://issuer.test/auth/v1", "authenticated", "ORG_OWNER", 300);
        var orgRoleReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/ai/conversations"))
                .header("Authorization", "Bearer " + orgOnlyToken)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        assertEquals(403, HttpClient.newHttpClient().send(orgRoleReq, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(before, calls.get());

        String wrongIssToken = signTestJwt("customer-1", "https://attacker.test/auth/v1", "authenticated", "CUSTOMER", 300);
        var wrongIssReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/ai/conversations"))
                .header("Authorization", "Bearer " + wrongIssToken)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        assertEquals(401, HttpClient.newHttpClient().send(wrongIssReq, HttpResponse.BodyHandlers.ofString()).statusCode());

        String wrongAudToken = signTestJwt("customer-1", "https://issuer.test/auth/v1", "service_role", "CUSTOMER", 300);
        var wrongAudReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/ai/conversations"))
                .header("Authorization", "Bearer " + wrongAudToken)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        assertEquals(401, HttpClient.newHttpClient().send(wrongAudReq, HttpResponse.BodyHandlers.ofString()).statusCode());

        String expiredToken = signTestJwt("customer-1", "https://issuer.test/auth/v1", "authenticated", "CUSTOMER", -120);
        var expiredReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/ai/conversations"))
                .header("Authorization", "Bearer " + expiredToken)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        assertEquals(401, HttpClient.newHttpClient().send(expiredReq, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(before, calls.get());
    }

    @Test
    void actuatorHealthIsPublicWhileOtherActuatorAndProtectedRoutesRequireAuth() throws Exception {
        HttpResponse<String> health = get("/actuator/health");
        assertNotEquals(401, health.statusCode(), "GET /actuator/health must not require JWT");
        assertNotEquals(403, health.statusCode(), "GET /actuator/health must not be forbidden");
        assertTrue(health.body().contains("\"status\""), "Expected Actuator health JSON body, got: " + health.body());

        assertEquals(401, get("/actuator/info").statusCode(), "Other /actuator/** endpoints must still require auth");
        assertEquals(401, get("/actuator/env").statusCode(), "Other /actuator/** endpoints must still require auth");

        var postHealth = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        assertEquals(401, HttpClient.newHttpClient().send(postHealth, HttpResponse.BodyHandlers.ofString()).statusCode(),
                "Non-GET /actuator/health must still require auth");

        assertEquals(401, get("/api/v1/households").statusCode(), "Protected API routes must still require auth");
    }

    @Test
    void httpClientPoolEvictsIdleConnectionsBeforeUpstreamKeepAliveTimeout() {
        assertEquals(Duration.ofSeconds(15), httpClientProperties.getPool().getMaxIdleTime());
        assertEquals(Duration.ofSeconds(5), httpClientProperties.getPool().getEvictionInterval());
    }

    private static String signTestJwt() throws Exception {
        return signTestJwt("customer-1", "https://issuer.test/auth/v1", "authenticated", "CUSTOMER", 300);
    }

    private static String signTestJwt(String sub, String iss, String aud, String role, long expOffsetSeconds) throws Exception {
        long now = Instant.now().getEpochSecond();
        String header = b64Url("{\"alg\":\"RS256\",\"kid\":\"gw-test-rsa\"}".getBytes(StandardCharsets.UTF_8));
        String claimsJson = String.format(
                "{\"sub\":\"%s\",\"iss\":\"%s\",\"aud\":\"%s\",\"iat\":%d,\"exp\":%d,\"app_metadata\":{\"roles\":[\"%s\"]}}",
                sub, iss, aud, now - 10, now + expOffsetSeconds, role);
        String payload = b64Url(claimsJson.getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(testRsaKeyPair.getPrivate());
        sig.update(signingInput.getBytes(StandardCharsets.UTF_8));
        return signingInput + "." + b64Url(sig.sign());
    }

    private static byte[] unsignedBytes(BigInteger value) {
        byte[] raw = value.toByteArray();
        if (raw.length > 1 && raw[0] == 0) {
            byte[] trimmed = new byte[raw.length - 1];
            System.arraycopy(raw, 1, trimmed, 0, trimmed.length);
            return trimmed;
        }
        return raw;
    }

    private static String b64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private HttpResponse<String> get(String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }
}
