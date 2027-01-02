package com.homecare.provider.service;

import com.homecare.provider.dto.ProviderDtos.OperatingBounds;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Short-TTL (15-30s, default 20s +/-10% jitter) day-level Redis cache for
 * {@link ProviderAvailabilityService}.
 *
 * <p>Keyed by {@code (serviceId, date, provinceCode, wardCode)} so Web (date-only) and AI
 * (date + startsAt/endsAt) share one cached day projection while requested-window checks run in
 * memory. Always fails open to the authoritative database loader when Redis is unavailable or
 * times out, and coalesces concurrent local cache misses via an in-flight map to curb stampedes.
 */
@Component
@ConditionalOnProperty(
        name = "homecare.cache.availability.enabled",
        havingValue = "true",
        matchIfMissing = true)
class ServiceAvailabilityCache {

    private static final Logger log = LoggerFactory.getLogger(ServiceAvailabilityCache.class);

    static final String KEY_PREFIX = "hc:availability:v1:";
    static final Duration MIN_TTL = Duration.ofSeconds(15);
    static final Duration MAX_TTL = Duration.ofSeconds(30);
    static final Duration DEFAULT_TTL = Duration.ofSeconds(20);

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final MeterRegistry metrics;
    private final Duration ttl;
    private final ConcurrentHashMap<String, CompletableFuture<AvailabilityDaySnapshot>> inFlight =
            new ConcurrentHashMap<>();

    ServiceAvailabilityCache(
            StringRedisTemplate redis,
            ObjectMapper mapper,
            MeterRegistry metrics,
            @Value("${homecare.cache.availability.ttl:PT20S}") Duration ttl) {
        if (ttl == null || ttl.compareTo(MIN_TTL) < 0 || ttl.compareTo(MAX_TTL) > 0) {
            throw new IllegalArgumentException(
                    "homecare.cache.availability.ttl must be between 15s and 30s, got: " + ttl);
        }
        this.redis = redis;
        this.mapper = mapper;
        this.metrics = metrics;
        this.ttl = ttl;
    }

    static String buildKey(UUID serviceId, LocalDate date, String normProvince, String normWard) {
        return KEY_PREFIX
                + serviceId
                + ":" + date
                + ":" + sanitizeSegment(normProvince)
                + ":" + sanitizeSegment(normWard);
    }

    private static String sanitizeSegment(String value) {
        if (value == null || value.isBlank()) {
            return "_";
        }
        return value.trim().toUpperCase(Locale.ROOT).replace(':', '_');
    }

    Duration configuredTtl() {
        return ttl;
    }

    Duration ttlWithJitter() {
        long baseMs = ttl.toMillis();
        long maxDeltaMs = Math.max(1L, baseMs / 10L);
        long deltaMs = ThreadLocalRandom.current().nextLong(-maxDeltaMs, maxDeltaMs + 1L);
        long boundedMs = Math.clamp(baseMs + deltaMs, MIN_TTL.toMillis(), MAX_TTL.toMillis());
        return Duration.ofMillis(boundedMs);
    }

    AvailabilityDaySnapshot getOrLoad(String key, Supplier<AvailabilityDaySnapshot> loader) {
        long start = System.nanoTime();
        boolean redisTransportFailed = false;
        try {
            String json = redis.opsForValue().get(key);
            if (json != null) {
                AvailabilityDaySnapshot cached = mapper.readValue(json, AvailabilityDaySnapshot.class);
                if (cached != null) {
                    record("hit", start);
                    return cached;
                }
            }
        } catch (JacksonException corrupt) {
            count("error");
            log.debug("Ignoring unreadable availability cache payload for key={}: {}", key, corrupt.getMessage());
        } catch (RuntimeException unavailable) {
            redisTransportFailed = true;
            count("error");
            log.debug("Availability cache read failed (fail-open to DB) for key={}: {}", key, unavailable.getMessage());
        }

        CompletableFuture<AvailabilityDaySnapshot> own = new CompletableFuture<>();
        CompletableFuture<AvailabilityDaySnapshot> existing = inFlight.putIfAbsent(key, own);
        if (existing != null) {
            try {
                AvailabilityDaySnapshot snapshot = existing.join();
                record("coalesced", start);
                return snapshot;
            } catch (CompletionException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                if (cause instanceof Error err) {
                    throw err;
                }
                throw ex;
            }
        }

        try {
            AvailabilityDaySnapshot loaded = loader.get();
            if (!redisTransportFailed && loaded != null) {
                try {
                    redis.opsForValue().set(key, mapper.writeValueAsString(loaded), ttlWithJitter());
                } catch (RuntimeException unavailable) {
                    count("error");
                    log.debug("Availability cache write failed for key={}: {}", key, unavailable.getMessage());
                }
            }
            own.complete(loaded);
            record("miss", start);
            return loaded;
        } catch (Throwable ex) {
            own.completeExceptionally(ex);
            throw ex;
        } finally {
            inFlight.remove(key, own);
        }
    }

    private void count(String outcome) {
        metrics.counter("homecare.availability.cache", "outcome", outcome).increment();
    }

    private void record(String outcome, long startNanos) {
        count(outcome);
        metrics.timer("homecare.availability.cache.duration", "outcome", outcome)
                .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
    }

    enum SnapshotOutcome {
        AVAILABLE_DATA,
        OUT_OF_COVERAGE,
        PROVIDER_INELIGIBLE,
        NO_AVAILABLE_TECHNICIAN
    }

    record EpochRange(long startEpochMilli, long endEpochMilli) {
    }

    record AnonymizedTechSlots(boolean online, List<EpochRange> freeRanges) {
    }

    record AvailabilityDaySnapshot(
            UUID serviceId,
            UUID providerId,
            SnapshotOutcome outcome,
            int durationMinutes,
            int immediateThresholdMinutes,
            int preBufferMinutes,
            int postBufferMinutes,
            OperatingBounds operatingBounds,
            Long minWorkStartEpochMilli,
            Long maxWorkEndEpochMilli,
            List<AnonymizedTechSlots> techSlots,
            List<EpochRange> suggestedWindowRanges) {

        static AvailabilityDaySnapshot outOfCoverage(UUID serviceId, UUID providerId, int durationMinutes) {
            return new AvailabilityDaySnapshot(
                    serviceId,
                    providerId,
                    SnapshotOutcome.OUT_OF_COVERAGE,
                    durationMinutes,
                    0,
                    0,
                    0,
                    null,
                    null,
                    null,
                    List.of(),
                    List.of());
        }

        static AvailabilityDaySnapshot providerIneligible(UUID serviceId, UUID providerId, int durationMinutes) {
            return new AvailabilityDaySnapshot(
                    serviceId,
                    providerId,
                    SnapshotOutcome.PROVIDER_INELIGIBLE,
                    durationMinutes,
                    0,
                    0,
                    0,
                    null,
                    null,
                    null,
                    List.of(),
                    List.of());
        }

        static AvailabilityDaySnapshot noAvailableTechnician(UUID serviceId, UUID providerId, int durationMinutes) {
            return new AvailabilityDaySnapshot(
                    serviceId,
                    providerId,
                    SnapshotOutcome.NO_AVAILABLE_TECHNICIAN,
                    durationMinutes,
                    0,
                    0,
                    0,
                    null,
                    null,
                    null,
                    List.of(),
                    List.of());
        }
    }
}
