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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.ReactiveDiscoveryClient;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayLoadBalancerRoutingTest {

    private static HttpServer instanceOne;
    private static HttpServer instanceTwo;
    private static final AtomicInteger hitsOne = new AtomicInteger();
    private static final AtomicInteger hitsTwo = new AtomicInteger();

    @MockitoBean
    private ReactiveStringRedisTemplate redisTemplate;

    @LocalServerPort
    private int port;

    @BeforeEach
    void setUpRedis() {
        when(redisTemplate.hasKey(anyString())).thenReturn(Mono.just(false));
        hitsOne.set(0);
        hitsTwo.set(0);
    }

    @DynamicPropertySource
    static void registerRoutes(DynamicPropertyRegistry registry) throws Exception {
        instanceOne = startBackend("review-1", hitsOne);
        instanceTwo = startBackend("review-2", hitsTwo);
        registry.add("SERVER_PORT", () -> "0");
        registry.add("EUREKA_ENABLED", () -> "false");
        registry.add("SUPABASE_JWKS_URI", () -> "http://127.0.0.1:1/unused-jwks.json");
        registry.add("SUPABASE_JWT_ISSUER", () -> "https://issuer.test/auth/v1");
        registry.add("SUPABASE_JWT_AUDIENCE", () -> "authenticated");
        registry.add("REVIEW_URL", () -> "lb://review-service");
        registry.add("COMMERCE_URL", () -> "lb://commerce-service");
    }

    @AfterAll
    static void stopBackends() {
        if (instanceOne != null) {
            instanceOne.stop(0);
        }
        if (instanceTwo != null) {
            instanceTwo.stop(0);
        }
    }

    @Test
    void distributesLbRoutesAcrossMultipleDiscoveredInstancesAndFailsClosedWhenMissing() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        for (int i = 0; i < 6; i++) {
            var req = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/api/v1/providers/p1/service-reviews"))
                    .header("X-Internal-Gateway-Secret", "spoofed-client-secret")
                    .GET()
                    .build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(resp.body()).contains("backend=review-");
            assertThat(resp.headers().firstValue("X-Correlation-Id")).isPresent();
        }

        assertThat(hitsOne.get()).isGreaterThan(0);
        assertThat(hitsTwo.get()).isGreaterThan(0);
        assertThat(hitsOne.get() + hitsTwo.get()).isEqualTo(6);

        var unavailable = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/products"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(unavailable.statusCode()).isEqualTo(503);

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

    @TestConfiguration
    static class StubDiscoveryConfig {
        @Bean
        ReactiveDiscoveryClient stubReactiveDiscoveryClient() {
            return new ReactiveDiscoveryClient() {
                @Override
                public String description() {
                    return "Stub ReactiveDiscoveryClient";
                }

                @Override
                public Flux<ServiceInstance> getInstances(String serviceId) {
                    if ("review-service".equals(serviceId)) {
                        return Flux.just(
                                new DefaultServiceInstance(
                                        "rev-1", "review-service", "127.0.0.1", instanceOne.getAddress().getPort(), false),
                                new DefaultServiceInstance(
                                        "rev-2", "review-service", "127.0.0.1", instanceTwo.getAddress().getPort(), false));
                    }
                    return Flux.empty();
                }

                @Override
                public Flux<String> getServices() {
                    return Flux.just("review-service");
                }
            };
        }
    }
}
