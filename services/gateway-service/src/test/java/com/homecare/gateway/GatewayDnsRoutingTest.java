package com.homecare.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Mono;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayDnsRoutingTest {

    private static HttpServer reviewBackend;
    private static final AtomicInteger reviewHits = new AtomicInteger();

    @MockitoBean
    private ReactiveStringRedisTemplate redisTemplate;

    @LocalServerPort
    private int port;

    @BeforeEach
    void setUpRedis() {
        when(redisTemplate.hasKey(anyString())).thenReturn(Mono.just(false));
        reviewHits.set(0);
    }

    @DynamicPropertySource
    static void registerRoutes(DynamicPropertyRegistry registry) throws Exception {
        reviewBackend = startBackend("review-dns", reviewHits);
        registry.add("SERVER_PORT", () -> "0");
        registry.add("SUPABASE_JWKS_URI", () -> "http://127.0.0.1:1/unused-jwks.json");
        registry.add("SUPABASE_JWT_ISSUER", () -> "https://issuer.test/auth/v1");
        registry.add("SUPABASE_JWT_AUDIENCE", () -> "authenticated");
        registry.add("REVIEW_URL", () -> "http://127.0.0.1:" + reviewBackend.getAddress().getPort());
        registry.add("COMMERCE_URL", () -> "http://127.0.0.1:1");
    }

    @AfterAll
    static void stopBackends() {
        if (reviewBackend != null) {
            reviewBackend.stop(0);
        }
    }

    @Test
    void routesDirectlyOverHttpDnsStripsSpoofedSecretAndEnforcesAuthBoundaries() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        for (int i = 0; i < 3; i++) {
            var req = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/api/v1/providers/p1/service-reviews"))
                    .header("X-Internal-Gateway-Secret", "spoofed-client-secret")
                    .GET()
                    .build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(resp.body()).isEqualTo("backend=review-dns");
            assertThat(resp.headers().firstValue("X-Correlation-Id")).isPresent();
        }
        assertThat(reviewHits.get()).isEqualTo(3);

        var unavailable = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/products"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(unavailable.statusCode()).isBetween(500, 504);

        var deniedInternal = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/internal/v1/health"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(deniedInternal.statusCode()).isEqualTo(403);

        var unauthenticatedProtected = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/orders"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(unauthenticatedProtected.statusCode()).isEqualTo(401);
    }

    private static HttpServer startBackend(String instanceName, AtomicInteger counter) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            counter.incrementAndGet();
            String secret = exchange.getRequestHeaders().getFirst("X-Internal-Gateway-Secret");
            String corrId = exchange.getRequestHeaders().getFirst("X-Correlation-Id");
            assertThat(secret).isEqualTo("homecare-internal-secret-2026");
            assertThat(corrId).isNotBlank();
            byte[] body = ("backend=" + instanceName).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }
}
