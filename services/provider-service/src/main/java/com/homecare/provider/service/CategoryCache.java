package com.homecare.provider.service;

import com.homecare.provider.service.ServiceCategoryService.ServiceCategoryResponse;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "homecare.cache.categories", havingValue = "true")
class CategoryCache {
    private static final String PREFIX = "hc:local:categories:v1:";
    private static final String VERSION = PREFIX + "generation";
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final MeterRegistry metrics;
    private final Duration ttl;

    CategoryCache(StringRedisTemplate redis, ObjectMapper mapper, MeterRegistry metrics,
                  @Value("${homecare.cache.ttl:PT5M}") Duration ttl) {
        this.redis = redis;
        this.mapper = mapper;
        this.metrics = metrics;
        this.ttl = ttl;
    }

    private void count(String outcome) {
        metrics.counter("homecare.category.cache", "outcome", outcome).increment();
    }

    Duration ttlWithJitter() {
        long ms = ttl.toMillis();
        if (ms <= 10) {
            return ttl;
        }
        long jitter = ThreadLocalRandom.current().nextLong(0, Math.max(1, ms / 10));
        return Duration.ofMillis(ms + jitter);
    }

    List<ServiceCategoryResponse> read(Supplier<List<ServiceCategoryResponse>> loader) {
        long start = System.nanoTime();
        String key;
        try {
            String generation = redis.opsForValue().get(VERSION);
            key = PREFIX + (generation == null ? "initial" : generation);
            String json = redis.opsForValue().get(key);
            if (json != null) {
                var items = mapper.readValue(json, ServiceCategoryResponse[].class);
                count("hit");
                metrics.timer("homecare.category.cache.duration", "outcome", "hit")
                        .record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
                return Arrays.asList(items);
            }
        } catch (RuntimeException unavailable) {
            count("error");
            return loader.get();
        }
        count("miss");
        var items = loader.get();
        try {
            redis.opsForValue().set(key, mapper.writeValueAsString(items), ttlWithJitter());
        } catch (RuntimeException unavailable) {
            count("error");
        }
        metrics.timer("homecare.category.cache.duration", "outcome", "miss")
                .record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        return items;
    }

    void invalidateAfterCommit() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            rotateGeneration();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                rotateGeneration();
            }
        });
    }

    private void rotateGeneration() {
        try {
            // Late readers can only repopulate the previous generation.
            redis.opsForValue().set(VERSION, UUID.randomUUID().toString());
        } catch (RuntimeException unavailable) {
            count("error");
        }
    }
}
