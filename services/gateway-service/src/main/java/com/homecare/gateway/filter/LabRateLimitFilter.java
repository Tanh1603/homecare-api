package com.homecare.gateway.filter;

import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Component
@ConditionalOnProperty(name = "homecare.quota.enabled", havingValue = "true")
@EnableConfigurationProperties(LabRateLimitFilter.Quotas.class)
class LabRateLimitFilter implements GlobalFilter, Ordered {
    @ConfigurationProperties("homecare.quota")
    record Quotas(Map<String, Integer> limits, List<String> trustedProxies) {
        int limit(String route) {
            int fallback = switch (route) {
                case "catalog", "admin" -> 120;
                case "search" -> 60;
                default -> 10;
            };
            return limits == null ? fallback : limits.getOrDefault(route, fallback);
        }
    }

    // One atomic update per request. Redis time avoids skew between gateway replicas.
    private static final RedisScript<Long> TAKE = RedisScript.of("""
        local rate = tonumber(ARGV[1])
        local time = redis.call('TIME')
        local now = time[1]*1000 + math.floor(time[2]/1000)
        local prev = redis.call('HMGET', KEYS[1], 'balance', 'updated')
        local tokens = math.min(rate, (tonumber(prev[1]) or rate)
            + math.max(0, now-(tonumber(prev[2]) or now))*rate/60000)
        local wait = 0
        if tokens >= 1 then tokens = tokens-1
        else wait = math.ceil((1-tokens)*60/rate) end
        redis.call('HSET', KEYS[1], 'balance', tokens, 'updated', now)
        redis.call('EXPIRE', KEYS[1], 120)
        return wait
        """, Long.class);

    private final ReactiveStringRedisTemplate redis;
    private final MeterRegistry metrics;
    private final Quotas quotas;

    LabRateLimitFilter(ReactiveStringRedisTemplate redis, MeterRegistry metrics, Quotas quotas) {
        this.redis = redis;
        this.metrics = metrics;
        this.quotas = quotas;
    }

    @Override
    public int getOrder() { return -50; }

    static String route(HttpMethod method, String path) {
        if (!path.startsWith("/api/v1/") || HttpMethod.OPTIONS.equals(method)) return null;
        String p = path.substring(8);
        if (p.startsWith("admin/")) return "admin";
        if (HttpMethod.GET.equals(method)) {
            if (p.equals("products") || p.equals("services")) return "search";
            if (p.startsWith("service-categories") || p.startsWith("products/") ||
                    p.startsWith("services/") || p.startsWith("providers/")) return "catalog";
        }
        if (!HttpMethod.POST.equals(method)) return null;
        if (p.equals("bookings") || p.equals("service-requests")) return "booking";
        if (p.equals("orders")) return "checkout";
        if (p.startsWith("ai/")) return "ai";
        if (p.startsWith("media")) return "upload";
        return null;
    }

    static String clientAddress(ServerHttpRequest request) {
        return clientAddress(request, List.of());
    }

    // Trusts rightmost X-Forwarded-For from explicit trustedProxies when configured,
    // or from private/loopback peers (single Caddy/Ingress hop) by default.
    static String clientAddress(ServerHttpRequest request, List<String> trustedProxies) {
        var remote = request.getRemoteAddress();
        if (remote == null) return "unknown";
        String host = remote.getHostString();
        boolean trustedProxy;
        if (trustedProxies != null && !trustedProxies.isEmpty()) {
            trustedProxy = trustedProxies.contains(host);
        } else {
            var addr = remote.getAddress();
            trustedProxy = addr != null
                    && (addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress());
        }
        if (trustedProxy) {
            String xff = request.getHeaders().getFirst("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                String[] parts = xff.split(",");
                for (int i = parts.length - 1; i >= 0; i--) {
                    String hop = parts[i].trim();
                    if (!hop.isEmpty()) return hop;
                }
            }
        }
        return host;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        var request = exchange.getRequest();
        String bucket = route(request.getMethod(), request.getPath().value());
        if (bucket == null) return chain.filter(exchange);
        String address = clientAddress(request, quotas.trustedProxies());
        int limit = quotas.limit(bucket);
        if (limit < 1) return Mono.error(new IllegalArgumentException("Expected positive rate"));
        return exchange.getPrincipal().map(Principal::getName).map(id -> "user:" + id)
                .defaultIfEmpty("peer:" + address)
                .flatMap(id -> redis.execute(TAKE, List.of("hc:lab:quota:" + bucket + ":" + id),
                        List.of(Integer.toString(limit))).single())
                .timeout(Duration.ofSeconds(1))
                .onErrorReturn(-1L)
                .flatMap(wait -> {
                    if (wait == 0) return chain.filter(exchange);
                    var response = exchange.getResponse();
                    boolean unavailable = wait < 0;
                    HttpStatus status = unavailable ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.TOO_MANY_REQUESTS;
                    String errorCode = unavailable ? "SERVICE_UNAVAILABLE" : "RATE_LIMIT_EXCEEDED";
                    String message = unavailable
                            ? "Rate limiter backend unavailable. Please retry shortly."
                            : "Too many requests. Please retry after the indicated delay.";
                    metrics.counter("homecare.quota.denied", "bucket", bucket,
                            "reason", unavailable ? "redis" : "limit").increment();
                    response.setStatusCode(status);
                    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    response.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1, wait)));
                    byte[] body = ("{\"success\":false,\"code\":" + status.value()
                            + ",\"errorCode\":\"" + errorCode + "\",\"message\":\"" + message + "\",\"data\":null}")
                            .getBytes(StandardCharsets.UTF_8);
                    return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
                });
    }
}
