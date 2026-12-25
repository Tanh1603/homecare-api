package com.homecare.provider.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

class CategoryCacheTest {
    @Test
    void unavailableRedisFallsBackToRepository() {
        var redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenThrow(new IllegalStateException("offline"));
        var registry = new SimpleMeterRegistry();
        var cache = new CategoryCache(redis, new ObjectMapper(), registry, Duration.ofMinutes(1));
        assertEquals(List.of(), cache.read(List::of));
        assertEquals(1.0, registry.get("homecare.category.cache").tag("outcome", "error").counter().count());
    }

    @Test
    @SuppressWarnings("unchecked")
    void invalidateAfterCommitOutsideTransactionRotatesGenerationImmediately() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        var cache = new CategoryCache(redis, new ObjectMapper(), new SimpleMeterRegistry(), Duration.ofMinutes(1));

        cache.invalidateAfterCommit();

        verify(ops).set(eq("hc:local:categories:v1:generation"), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void invalidateAfterCommitInsideTransactionDefersUntilCommit() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        var cache = new CategoryCache(redis, new ObjectMapper(), new SimpleMeterRegistry(), Duration.ofMinutes(1));

        TransactionSynchronizationManager.initSynchronization();
        try {
            cache.invalidateAfterCommit();
            verify(ops, never()).set(anyString(), anyString());

            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(TransactionSynchronization::afterCommit);
            verify(ops).set(eq("hc:local:categories:v1:generation"), anyString());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void invalidateAfterCommitDoesNotRotateWhenTransactionRollsBack() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        var cache = new CategoryCache(redis, new ObjectMapper(), new SimpleMeterRegistry(), Duration.ofMinutes(1));

        TransactionSynchronizationManager.initSynchronization();
        try {
            cache.invalidateAfterCommit();
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            verify(ops, never()).set(anyString(), anyString());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void cacheWriteFailureAfterMissStillReturnsLoadedItems() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenReturn(null);
        org.mockito.Mockito.doThrow(new IllegalStateException("redis write failed"))
                .when(ops).set(anyString(), anyString(), org.mockito.ArgumentMatchers.any(Duration.class));

        var registry = new SimpleMeterRegistry();
        var cache = new CategoryCache(redis, new ObjectMapper(), registry, Duration.ofMinutes(1));
        assertEquals(List.of(), cache.read(List::of));
        assertEquals(1.0, registry.get("homecare.category.cache").tag("outcome", "miss").counter().count());
        assertEquals(1.0, registry.get("homecare.category.cache").tag("outcome", "error").counter().count());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cacheHitServesCachedPayloadWithoutCallingLoaderAndAddsBoundedJitter() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get("hc:local:categories:v1:generation")).thenReturn("gen-42");
        when(ops.get("hc:local:categories:v1:gen-42")).thenReturn("[]");

        var registry = new SimpleMeterRegistry();
        var ttl = Duration.ofMinutes(5);
        var cache = new CategoryCache(redis, new ObjectMapper(), registry, ttl);

        var loaded = cache.read(() -> {
            throw new AssertionError("Loader must not be called on cache hit");
        });
        assertEquals(List.of(), loaded);
        assertEquals(1.0, registry.get("homecare.category.cache").tag("outcome", "hit").counter().count());
        assertEquals(1L, registry.get("homecare.category.cache.duration").tag("outcome", "hit").timer().count());

        var jittered = cache.ttlWithJitter();
        org.junit.jupiter.api.Assertions.assertTrue(
                jittered.compareTo(ttl) >= 0 && jittered.compareTo(ttl.plusSeconds(30)) <= 0,
                "TTL jitter must stay within [ttl, ttl + 10%]");
    }
}
