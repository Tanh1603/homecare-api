package com.homecare.gateway.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

class LabRateLimitFilterTest {
    @Test
    void distinguishesRoutesAndSkipsStreamsCallbacksAndProbes() {
        assertEquals("booking", LabRateLimitFilter.route(HttpMethod.POST, "/api/v1/bookings"));
        assertEquals("search", LabRateLimitFilter.route(HttpMethod.GET, "/api/v1/services"));
        assertNull(LabRateLimitFilter.route(HttpMethod.GET, "/api/v1/ai/runs/1/stream"));
        assertNull(LabRateLimitFilter.route(HttpMethod.GET, "/api/v1/payments/vnpay/ipn"));
        assertNull(LabRateLimitFilter.route(HttpMethod.GET, "/actuator/health"));
        assertEquals(2, new LabRateLimitFilter.Quotas(Map.of("booking",2)).limit("booking"));
    }
}
