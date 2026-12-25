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
import java.util.List;
import java.util.Map;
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

class LabRateLimitFilterTest {
    @Test
    void distinguishesRoutesAndSkipsStreamsCallbacksAndProbes() {
        assertEquals("booking", LabRateLimitFilter.route(HttpMethod.POST, "/api/v1/bookings"));
        assertEquals("search", LabRateLimitFilter.route(HttpMethod.GET, "/api/v1/services"));
        assertNull(LabRateLimitFilter.route(HttpMethod.GET, "/api/v1/ai/runs/1/stream"));
        assertNull(LabRateLimitFilter.route(HttpMethod.GET, "/api/v1/payments/vnpay/ipn"));
        assertNull(LabRateLimitFilter.route(HttpMethod.GET, "/actuator/health"));
        assertEquals(2, new LabRateLimitFilter.Quotas(Map.of("booking", 2), List.of()).limit("booking"));
    }

    @Test
    void usesRightmostForwardedIpOnlyFromTrustedProxy() {
        var behindCaddy = MockServerHttpRequest.get("/api/v1/services")
                .remoteAddress(new InetSocketAddress("172.18.0.2", 44321))
                .header("X-Forwarded-For", "198.51.100.9, 203.0.113.42")
                .build();
        assertEquals("203.0.113.42", LabRateLimitFilter.clientAddress(behindCaddy));

        var directPublicSpoofingXff = MockServerHttpRequest.get("/api/v1/services")
                .remoteAddress(new InetSocketAddress("203.0.113.99", 51234))
                .header("X-Forwarded-For", "1.2.3.4")
                .build();
        assertEquals("203.0.113.99", LabRateLimitFilter.clientAddress(directPublicSpoofingXff));

        var directLocalWithoutXff = MockServerHttpRequest.get("/api/v1/services")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 51234))
                .build();
        assertEquals("127.0.0.1", LabRateLimitFilter.clientAddress(directLocalWithoutXff));

        // Explicit trustedProxies restricts trust strictly to listed proxy IPs
        assertEquals("203.0.113.42", LabRateLimitFilter.clientAddress(behindCaddy, List.of("172.18.0.2")));
        assertEquals("172.18.0.2", LabRateLimitFilter.clientAddress(behindCaddy, List.of("10.0.0.5")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void returnsApiEnvelopeOnRateLimitAndRedisUnavailableAndSharesKeyAcrossReplicas() {
        var redis = mock(ReactiveStringRedisTemplate.class);
        var quotas = new LabRateLimitFilter.Quotas(Map.of("booking", 5), List.of("172.18.0.2"));
        var replicaA = new LabRateLimitFilter(redis, new SimpleMeterRegistry(), quotas);
        var replicaB = new LabRateLimitFilter(redis, new SimpleMeterRegistry(), quotas);
        GatewayFilterChain chain = ex -> Mono.empty();

        // Replica A: rate-limited (wait=7s) -> 429 JSON envelope with Retry-After
        when(redis.execute(any(RedisScript.class), eq(List.of("hc:lab:quota:booking:peer:203.0.113.42")), eq(List.of("5"))))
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

        // Replica B: same client hits same shared Redis key, Redis throws -> 503 JSON envelope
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
        verify(redis, times(2)).execute(any(RedisScript.class), eq(List.of("hc:lab:quota:booking:peer:203.0.113.42")), eq(List.of("5")));
    }
}
