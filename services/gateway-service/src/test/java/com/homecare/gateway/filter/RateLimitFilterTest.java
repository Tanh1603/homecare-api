package com.homecare.gateway.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetSocketAddress;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class RateLimitFilterTest {
    @Test
    void distinguishesRoutesAndSkipsStreamsCallbacksAndProbes() {
        assertEquals("booking", RateLimitFilter.route(HttpMethod.POST, "/api/v1/bookings"));
        assertEquals("checkout", RateLimitFilter.route(HttpMethod.POST, "/api/v1/orders"));
        assertEquals("search", RateLimitFilter.route(HttpMethod.GET, "/api/v1/services"));
        assertEquals("catalog", RateLimitFilter.route(HttpMethod.GET, "/api/v1/service-categories"));
        assertEquals("read", RateLimitFilter.route(HttpMethod.GET, "/api/v1/bookings"));
        assertEquals("auth", RateLimitFilter.route(HttpMethod.POST, "/api/v1/organizations"));
        assertEquals("ai", RateLimitFilter.route(HttpMethod.POST, "/api/v1/ai/conversations"));
        assertEquals("upload", RateLimitFilter.route(HttpMethod.POST, "/api/v1/media/presign"));
        assertEquals("admin", RateLimitFilter.route(HttpMethod.GET, "/api/v1/admin/users"));
        assertNull(RateLimitFilter.route(HttpMethod.GET, "/api/v1/ai/runs/1/stream"));
        assertNull(RateLimitFilter.route(HttpMethod.GET, "/api/v1/payments/vnpay/ipn"));
        assertNull(RateLimitFilter.route(HttpMethod.POST, "/api/v1/payments/vnpay/ipn"));
        assertNull(RateLimitFilter.route(HttpMethod.GET, "/actuator/health"));
        assertNull(RateLimitFilter.route(HttpMethod.OPTIONS, "/api/v1/bookings"));

        var quotas = new RateLimitFilter.Quotas(Map.of("booking", 2), Map.of("booking", 4), List.of(), List.of("catalog"));
        assertEquals(2, quotas.limit("booking"));
        assertEquals(4, quotas.burst("booking"));
        assertTrue(quotas.isFailOpen("catalog"));
    }

    @Test
    void usesRightmostForwardedIpOnlyFromTrustedProxy() {
        var behindCaddy = MockServerHttpRequest.get("/api/v1/services")
                .remoteAddress(new InetSocketAddress("172.18.0.2", 44321))
                .header("X-Forwarded-For", "198.51.100.9, 203.0.113.42")
                .build();
        assertEquals("203.0.113.42", RateLimitFilter.clientAddress(behindCaddy));

        var directPublicSpoofingXff = MockServerHttpRequest.get("/api/v1/services")
                .remoteAddress(new InetSocketAddress("203.0.113.99", 51234))
                .header("X-Forwarded-For", "1.2.3.4")
                .build();
        assertEquals("203.0.113.99", RateLimitFilter.clientAddress(directPublicSpoofingXff));

        var directLocalWithoutXff = MockServerHttpRequest.get("/api/v1/services")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 51234))
                .build();
        assertEquals("127.0.0.1", RateLimitFilter.clientAddress(directLocalWithoutXff));

        assertEquals("203.0.113.42", RateLimitFilter.clientAddress(behindCaddy, List.of("172.18.0.2")));
        assertEquals("172.18.0.2", RateLimitFilter.clientAddress(behindCaddy, List.of("10.0.0.5")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void enforcesQuotaSharesKeyAcrossReplicasAndIsolatesAuthenticatedUsers() {
        var redis = mock(ReactiveStringRedisTemplate.class);
        var registry = new SimpleMeterRegistry();
        var quotas = new RateLimitFilter.Quotas(
                Map.of("booking", 5), Map.of("booking", 10), List.of("172.18.0.2"), List.of("catalog"));
        var replicaA = new RateLimitFilter(redis, registry, quotas);
        var replicaB = new RateLimitFilter(redis, registry, quotas);
        var passed = new AtomicInteger();
        GatewayFilterChain chain = ex -> {
            passed.incrementAndGet();
            return Mono.empty();
        };

        // Under-limit authenticated user-1 -> allowed
        when(redis.execute(any(RedisScript.class), eq(List.of("hc:quota:booking:user:user-1")), eq(List.of("5", "10"))))
                .thenReturn(Flux.just(0L));
        var user1Ex = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/bookings").build())
                .mutate().principal(Mono.just((Principal) () -> "user-1")).build();
        replicaA.filter(user1Ex, chain).block();
        assertEquals(1, passed.get());

        // Over-limit anonymous client across two replicas -> shared key, 429 JSON envelope
        when(redis.execute(any(RedisScript.class), eq(List.of("hc:quota:booking:peer:203.0.113.42")), eq(List.of("5", "10"))))
                .thenReturn(Flux.just(7L));
        var ex1 = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/bookings")
                .remoteAddress(new InetSocketAddress("172.18.0.2", 40000))
                .header("X-Forwarded-For", "203.0.113.42")
                .build());
        replicaA.filter(ex1, chain).block();
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, ex1.getResponse().getStatusCode());
        assertEquals("7", ex1.getResponse().getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        String body429 = ex1.getResponse().getBodyAsString().block();
        assertTrue(body429 != null && body429.contains("\"errorCode\":\"RATE_LIMIT_EXCEEDED\""));

        // Replica B: Redis unavailable on write route -> fail-closed 503 JSON envelope
        when(redis.execute(any(RedisScript.class), anyList(), anyList()))
                .thenReturn(Flux.error(new IllegalStateException("redis down")));
        var ex2 = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/bookings")
                .remoteAddress(new InetSocketAddress("172.18.0.2", 40001))
                .header("X-Forwarded-For", "203.0.113.42")
                .build());
        replicaB.filter(ex2, chain).block();
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex2.getResponse().getStatusCode());
        String body503 = ex2.getResponse().getBodyAsString().block();
        assertTrue(body503 != null && body503.contains("\"errorCode\":\"SERVICE_UNAVAILABLE\""));
        verify(redis, times(2)).execute(any(RedisScript.class), eq(List.of("hc:quota:booking:peer:203.0.113.42")), eq(List.of("5", "10")));

        // Redis unavailable on fail-open read route ("catalog") -> allowed
        var exCatalog = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/service-categories")
                .remoteAddress(new InetSocketAddress("172.18.0.2", 40002))
                .header("X-Forwarded-For", "203.0.113.42")
                .build());
        replicaB.filter(exCatalog, chain).block();
        assertEquals(2, passed.get());
    }
}
