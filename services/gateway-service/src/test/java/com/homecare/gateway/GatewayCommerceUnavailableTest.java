package com.homecare.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Journey H (v0.2 readiness): proves Gateway and all v0.1 service-only routes
 * remain healthy and responsive when commerce-service is completely unreachable.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayCommerceUnavailableTest {

    private static HttpServer serviceUpstream;
    private static int deadCommercePort;
    @LocalServerPort private int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        registry.add("SERVER_PORT", () -> "0");
        registry.add("SUPABASE_JWKS_URI", () -> "http://127.0.0.1:1/unused-test-jwks");

        serviceUpstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serviceUpstream.createContext("/", exchange -> {
            byte[] body = ("OK " + exchange.getRequestMethod() + " " + exchange.getRequestURI())
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        serviceUpstream.start();

        try (ServerSocket socket = new ServerSocket(0)) {
            deadCommercePort = socket.getLocalPort();
        }

        String v01Upstream = "http://127.0.0.1:" + serviceUpstream.getAddress().getPort();
        String deadCommerce = "http://127.0.0.1:" + deadCommercePort;
        registry.add("HOUSEHOLD_URL", () -> v01Upstream);
        registry.add("PROVIDER_URL", () -> v01Upstream);
        registry.add("BOOKING_URL", () -> v01Upstream);
        registry.add("REVIEW_URL", () -> v01Upstream);
        registry.add("NOTIFICATION_URL", () -> v01Upstream);
        registry.add("MEDIA_URL", () -> v01Upstream);
        registry.add("COMMERCE_URL", () -> deadCommerce);
    }

    @AfterAll
    static void shutdown() {
        if (serviceUpstream != null) {
            serviceUpstream.stop(0);
        }
    }

    @Test
    void v01ServiceOnlyRoutesStayHealthyWhenCommerceIsDown() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        for (String path : List.of(
                "/api/v1/services",
                "/api/v1/service-categories",
                "/api/v1/providers/p1/service-reviews")) {
            var req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
            var resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode(), "Expected healthy v0.1 route for " + path);
            assertTrue(resp.body().startsWith("OK GET " + path));
        }

        // Commerce route fails cleanly without affecting Gateway or v0.1 routes
        var commerceReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/products"))
                .GET().build();
        var commerceResp = client.send(commerceReq, HttpResponse.BodyHandlers.ofString());
        assertTrue(commerceResp.statusCode() >= 500, "Dead commerce upstream must fail closed >=500");

        // Verify v0.1 route remains healthy immediately after commerce failure
        var afterReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/services"))
                .GET().build();
        var afterResp = client.send(afterReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, afterResp.statusCode());
    }
}
