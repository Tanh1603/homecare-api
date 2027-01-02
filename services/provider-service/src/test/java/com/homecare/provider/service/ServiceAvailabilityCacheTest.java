package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homecare.common.error.DomainException;
import com.homecare.provider.dto.ProviderDtos.OperatingBounds;
import com.homecare.provider.exception.ProviderErrorCode;
import com.homecare.provider.service.ServiceAvailabilityCache.AnonymizedTechSlots;
import com.homecare.provider.service.ServiceAvailabilityCache.AvailabilityDaySnapshot;
import com.homecare.provider.service.ServiceAvailabilityCache.EpochRange;
import com.homecare.provider.service.ServiceAvailabilityCache.SnapshotOutcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.ObjectMapper;

class ServiceAvailabilityCacheTest {

    private static AvailabilityDaySnapshot sampleSnapshot(UUID serviceId, UUID providerId) {
        return new AvailabilityDaySnapshot(
                serviceId,
                providerId,
                SnapshotOutcome.AVAILABLE_DATA,
                60,
                120,
                25,
                5,
                new OperatingBounds("08:00", "18:00"),
                1_798_938_000_000L,
                1_798_974_000_000L,
                List.of(new AnonymizedTechSlots(
                        true,
                        List.of(new EpochRange(1_798_938_000_000L, 1_798_974_000_000L)))),
                List.of(new EpochRange(1_798_939_800_000L, 1_798_972_200_000L)));
    }

    @Test
    void rejectsConfiguredTtlOutsideAllowed15To30SecondWindowAndBoundsJitter() {
        var redis = mock(StringRedisTemplate.class);
        var mapper = new ObjectMapper();
        var metrics = new SimpleMeterRegistry();

        assertThatThrownBy(() -> new ServiceAvailabilityCache(redis, mapper, metrics, Duration.ofSeconds(14)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ServiceAvailabilityCache(redis, mapper, metrics, Duration.ofSeconds(31)))
                .isInstanceOf(IllegalArgumentException.class);

        for (long baseSeconds : List.of(15L, 20L, 30L)) {
            Duration base = Duration.ofSeconds(baseSeconds);
            var cache = new ServiceAvailabilityCache(redis, mapper, metrics, base);
            long minAllowedMs = Math.max(15_000L, base.toMillis() - base.toMillis() / 10L);
            long maxAllowedMs = Math.min(30_000L, base.toMillis() + base.toMillis() / 10L);
            for (int i = 0; i < 200; i++) {
                Duration jittered = cache.ttlWithJitter();
                assertThat(jittered.toMillis()).isBetween(minAllowedMs, maxAllowedMs);
            }
        }
    }

    @Test
    void sharedDayKeyNormalizesAreaAndExcludesStartsAt() {
        UUID serviceId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2027, 1, 3);
        String webKey = ServiceAvailabilityCache.buildKey(serviceId, date, " 79 ", "");
        String aiKey = ServiceAvailabilityCache.buildKey(serviceId, date, "79", null);
        assertThat(webKey).isEqualTo(aiKey);
        assertThat(webKey).isEqualTo("hc:availability:v1:" + serviceId + ":2027-01-03:79:_");
    }

    @Test
    @SuppressWarnings("unchecked")
    void cacheHitServesDeserializedSnapshotWithoutInvokingLoaderAndStoresNoTechnicianPii() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        var mapper = new ObjectMapper();
        var metrics = new SimpleMeterRegistry();
        var cache = new ServiceAvailabilityCache(redis, mapper, metrics, Duration.ofSeconds(20));

        UUID serviceId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        String key = ServiceAvailabilityCache.buildKey(serviceId, LocalDate.of(2027, 1, 3), "79", "26734");
        AvailabilityDaySnapshot snapshot = sampleSnapshot(serviceId, providerId);
        String json = mapper.writeValueAsString(snapshot);

        // Verify cached payload never contains technician identifiers or personal names.
        assertThat(json).doesNotContain("technicianId").doesNotContain("fullName").doesNotContain("phone");

        when(ops.get(key)).thenReturn(json);

        AvailabilityDaySnapshot loaded = cache.getOrLoad(key, () -> {
            throw new AssertionError("DB loader must not run on cache hit");
        });

        assertThat(loaded).isEqualTo(snapshot);
        assertThat(metrics.get("homecare.availability.cache").tag("outcome", "hit").counter().count()).isEqualTo(1.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisReadTimeoutFailsOpenToAuthoritativeLoaderAndSkipsRedundantWrite() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenThrow(new IllegalStateException("Redis command timed out"));

        var metrics = new SimpleMeterRegistry();
        var cache = new ServiceAvailabilityCache(redis, new ObjectMapper(), metrics, Duration.ofSeconds(20));
        AvailabilityDaySnapshot expected = sampleSnapshot(UUID.randomUUID(), UUID.randomUUID());

        AvailabilityDaySnapshot actual = cache.getOrLoad("hc:availability:v1:timeout", () -> expected);

        assertThat(actual).isEqualTo(expected);
        verify(ops, never()).set(anyString(), anyString(), any(Duration.class));
        assertThat(metrics.get("homecare.availability.cache").tag("outcome", "error").counter().count()).isEqualTo(1.0);
        assertThat(metrics.get("homecare.availability.cache").tag("outcome", "miss").counter().count()).isEqualTo(1.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void corruptPayloadFallsBackToLoaderAndOverwritesCacheEntry() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get("hc:availability:v1:corrupt")).thenReturn("{not-valid-json");

        var metrics = new SimpleMeterRegistry();
        var cache = new ServiceAvailabilityCache(redis, new ObjectMapper(), metrics, Duration.ofSeconds(20));
        AvailabilityDaySnapshot expected = sampleSnapshot(UUID.randomUUID(), UUID.randomUUID());

        AvailabilityDaySnapshot actual = cache.getOrLoad("hc:availability:v1:corrupt", () -> expected);

        assertThat(actual).isEqualTo(expected);
        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(ops).set(eq("hc:availability:v1:corrupt"), anyString(), ttlCaptor.capture());
        assertThat(ttlCaptor.getValue().toMillis()).isBetween(18_000L, 22_000L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisWriteFailureAfterMissStillReturnsAuthoritativeSnapshot() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenReturn(null);
        doThrow(new IllegalStateException("Redis write failed"))
                .when(ops).set(anyString(), anyString(), any(Duration.class));

        var metrics = new SimpleMeterRegistry();
        var cache = new ServiceAvailabilityCache(redis, new ObjectMapper(), metrics, Duration.ofSeconds(20));
        AvailabilityDaySnapshot expected = sampleSnapshot(UUID.randomUUID(), UUID.randomUUID());

        AvailabilityDaySnapshot actual = cache.getOrLoad("hc:availability:v1:write-fail", () -> expected);

        assertThat(actual).isEqualTo(expected);
        assertThat(metrics.get("homecare.availability.cache").tag("outcome", "error").counter().count()).isEqualTo(1.0);
        assertThat(metrics.get("homecare.availability.cache").tag("outcome", "miss").counter().count()).isEqualTo(1.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void concurrentMissesCoalesceIntoSingleDatabaseLoad() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenReturn(null);

        var metrics = new SimpleMeterRegistry();
        var cache = new ServiceAvailabilityCache(redis, new ObjectMapper(), metrics, Duration.ofSeconds(20));
        AvailabilityDaySnapshot expected = sampleSnapshot(UUID.randomUUID(), UUID.randomUUID());

        int threads = 8;
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch loaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLoader = new CountDownLatch(1);
        AtomicInteger dbCalls = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<AvailabilityDaySnapshot>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Callable<AvailabilityDaySnapshot> task = () -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    return cache.getOrLoad("hc:availability:v1:hot-key", () -> {
                        dbCalls.incrementAndGet();
                        loaderEntered.countDown();
                        try {
                            releaseLoader.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                        return expected;
                    });
                };
                futures.add(pool.submit(task));
            }
            startGate.countDown();
            assertThat(loaderEntered.await(5, TimeUnit.SECONDS)).isTrue();
            // Give sibling threads a moment to park on the leader's CompletableFuture.
            Thread.sleep(60);
            releaseLoader.countDown();

            for (Future<AvailabilityDaySnapshot> f : futures) {
                assertThat(f.get(5, TimeUnit.SECONDS)).isEqualTo(expected);
            }
            assertThat(dbCalls.get()).isEqualTo(1);
            assertThat(metrics.get("homecare.availability.cache").tag("outcome", "miss").counter().count())
                    .isEqualTo(1.0);
            assertThat(metrics.get("homecare.availability.cache").tag("outcome", "coalesced").counter().count())
                    .isEqualTo(threads - 1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void loaderExceptionIsNotCachedAndDoesNotPoisonSubsequentCalls() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenReturn(null);

        var metrics = new SimpleMeterRegistry();
        var cache = new ServiceAvailabilityCache(redis, new ObjectMapper(), metrics, Duration.ofSeconds(20));

        assertThatThrownBy(() -> cache.getOrLoad("hc:availability:v1:missing", () -> {
            throw new DomainException(ProviderErrorCode.SERVICE_NOT_FOUND);
        })).isInstanceOf(DomainException.class);

        verify(ops, never()).set(anyString(), anyString(), any(Duration.class));

        // Subsequent call must execute cleanly (no leaked failed future in inFlight map).
        AvailabilityDaySnapshot recovered = sampleSnapshot(UUID.randomUUID(), UUID.randomUUID());
        assertThat(cache.getOrLoad("hc:availability:v1:missing", () -> recovered)).isEqualTo(recovered);
    }
}
