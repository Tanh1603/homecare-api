package com.homecare.gateway.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.net.InetSocketAddress;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;

class LabRateLimitFilterTest {
    @Test
    void distinguishesRoutesAndSkipsStreamsCallbacksAndProbes() {
        assertEquals("booking", LabRateLimitFilter.route(HttpMethod.POST, "/api/v1/bookings"));
        assertEquals("search", LabRateLimitFilter.route(HttpMethod.GET, "/api/v1/services"));
        assertNull(LabRateLimitFilter.route(HttpMethod.GET, "/api/v1/ai/runs/1/stream"));
        assertNull(LabRateLimitFilter.route(HttpMethod.GET, "/api/v1/payments/vnpay/ipn"));
        assertNull(LabRateLimitFilter.route(HttpMethod.GET, "/actuator/health"));
        assertEquals(2, new LabRateLimitFilter.Quotas(Map.of("booking", 2)).limit("booking"));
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
    }
}
