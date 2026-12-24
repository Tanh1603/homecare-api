package com.homecare.provider.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;

class CategoryCacheTest {
    @Test
    void unavailableRedisFallsBackToRepository() {
        var redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenThrow(new IllegalStateException("offline"));
        var registry = new SimpleMeterRegistry();
        var cache = new CategoryCache(redis, new ObjectMapper(), registry, Duration.ofMinutes(1));
        assertEquals(List.of(), cache.read(List::of));
        assertEquals(1.0, registry.get("homecare.category.cache").tag("outcome","error").counter().count());
    }
}
