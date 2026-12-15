package com.homecare.review.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.review.dto.ReviewDtos.ProductRatingSnapshot;
import com.homecare.review.dto.ReviewDtos.ProviderRatingSnapshot;
import com.homecare.review.entity.ReviewOutboxEventEntity;
import com.homecare.review.entity.ReviewRatingAggregateEntity;
import com.homecare.review.entity.ReviewRatingAggregateEntity.AggregateKey;
import com.homecare.review.repository.ReviewOutboxEventRepository;
import com.homecare.review.repository.ReviewRatingAggregateRepository;
import com.homecare.review.repository.ReviewRepository;

import tools.jackson.databind.ObjectMapper;

/**
 * Serializes per-target rating aggregate calculation under a DB row lock and enqueues durable
 * transactional outbox events in the same transaction as review mutations (D-31).
 * Delivery to RabbitMQ is performed asynchronously by {@link ReviewOutboxRelayWorker}.
 */
@Service
public class ReviewRatingEventPublisher {

    public static final String TARGET_SERVICE = "SERVICE_BOOKING";
    public static final String TARGET_PRODUCT = "PRODUCT_ORDER_LINE";

    private final ReviewRepository reviewRepository;
    private final ReviewRatingAggregateRepository aggregateRepository;
    private final ReviewOutboxEventRepository outboxRepository;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final TransactionTemplate requiresNewTx;

    public ReviewRatingEventPublisher(
            ReviewRepository reviewRepository,
            ReviewRatingAggregateRepository aggregateRepository,
            ReviewOutboxEventRepository outboxRepository,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager) {
        this.reviewRepository = reviewRepository;
        this.aggregateRepository = aggregateRepository;
        this.outboxRepository = outboxRepository;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public ProviderRatingSnapshot enqueueProviderRatingUpdate(UUID providerId) {
        if (providerId == null) {
            return null;
        }
        AggregateResult result = recomputeAndEnqueueInCurrentTx(
                TARGET_SERVICE,
                providerId,
                "PROVIDER",
                DomainEventContracts.REVIEW_RATING_UPDATED,
                "providerId");
        return new ProviderRatingSnapshot(
                providerId, result.ratingAvg(), result.reviewCount(), result.revision(), result.calculatedAt());
    }

    public ProductRatingSnapshot enqueueProductRatingUpdate(UUID productId) {
        if (productId == null) {
            return null;
        }
        AggregateResult result = recomputeAndEnqueueInCurrentTx(
                TARGET_PRODUCT,
                productId,
                "PRODUCT",
                DomainEventContracts.REVIEW_PRODUCT_RATING_UPDATED,
                "productId");
        return new ProductRatingSnapshot(
                productId, result.ratingAvg(), result.reviewCount(), result.revision(), result.calculatedAt());
    }

    public List<ProviderRatingSnapshot> resyncProviderRatings(UUID providerId) {
        return resyncProviderRatings(providerId, null);
    }

    public List<ProviderRatingSnapshot> resyncProviderRatings(UUID providerId, List<UUID> providerIds) {
        Set<UUID> targets = new LinkedHashSet<>();
        if (providerId != null) {
            targets.add(providerId);
        }
        if (providerIds != null) {
            providerIds.stream().filter(Objects::nonNull).forEach(targets::add);
        }
        if (targets.isEmpty()) {
            targets.addAll(reviewRepository.findDistinctServiceProviderIds());
        }
        List<ProviderRatingSnapshot> snapshots = new ArrayList<>();
        for (UUID id : targets) {
            ProviderRatingSnapshot snap = transactionTemplate.execute(status -> enqueueProviderRatingUpdate(id));
            if (snap != null) {
                snapshots.add(snap);
            }
        }
        return snapshots;
    }

    public List<ProductRatingSnapshot> resyncProductRatings(UUID productId, List<UUID> productIds) {
        Set<UUID> targets = new LinkedHashSet<>();
        if (productId != null) {
            targets.add(productId);
        }
        if (productIds != null) {
            productIds.stream().filter(Objects::nonNull).forEach(targets::add);
        }
        if (targets.isEmpty()) {
            targets.addAll(reviewRepository.findDistinctProductIds());
        }
        List<ProductRatingSnapshot> snapshots = new ArrayList<>();
        for (UUID id : targets) {
            ProductRatingSnapshot snap = transactionTemplate.execute(status -> enqueueProductRatingUpdate(id));
            if (snap != null) {
                snapshots.add(snap);
            }
        }
        return snapshots;
    }

    private AggregateResult recomputeAndEnqueueInCurrentTx(
            String targetType,
            UUID targetId,
            String aggregateType,
            String routingKey,
            String targetIdField) {
        Instant now = Instant.now();
        ReviewRatingAggregateEntity aggregate = lockOrCreateAggregate(targetType, targetId, now);

        List<Object[]> rows = reviewRepository.summarizePublishedReviewsByTarget(targetType, targetId);
        long count = 0L;
        double roundedAvg = 0.0;
        if (rows != null && !rows.isEmpty()) {
            Object[] row = rows.getFirst();
            count = row[1] instanceof Number n ? n.longValue() : 0L;
            if (count > 0) {
                double rawAvg = row[0] instanceof Number n ? n.doubleValue() : 0.0;
                roundedAvg = BigDecimal.valueOf(rawAvg)
                        .setScale(2, RoundingMode.HALF_UP)
                        .doubleValue();
            }
        }

        Instant prevCalc = aggregate.getCalculatedAt();
        Instant calculatedAt = (prevCalc != null && !now.isAfter(prevCalc))
                ? prevCalc.plusNanos(1_000)
                : now;
        aggregateRepository.incrementAndUpdate(targetType, targetId, roundedAvg, (int) count, calculatedAt);
        ReviewRatingAggregateEntity updated = aggregateRepository.findById(new AggregateKey(targetType, targetId))
                .orElseThrow(() -> new IllegalStateException(
                        "Missing review_rating_aggregates row after update for " + targetType + ":" + targetId));
        long nextRevision = updated.getRevision();

        String payloadJson = buildEnvelopeJson(
                routingKey, targetIdField, targetId, roundedAvg, (int) count, nextRevision, calculatedAt);

        ReviewOutboxEventEntity outbox = ReviewOutboxEventEntity.builder()
                .id(UUID.randomUUID())
                .aggregateType(aggregateType)
                .aggregateId(targetId)
                .routingKey(routingKey)
                .payloadJson(payloadJson)
                .status(EntityStatus.PENDING.name())
                .retryCount(0)
                .nextAttemptAt(now)
                .createdAt(now)
                .build();
        outboxRepository.save(outbox);

        return new AggregateResult(roundedAvg, (int) count, nextRevision, calculatedAt);
    }

    private String buildEnvelopeJson(
            String eventType,
            String targetIdField,
            UUID targetId,
            double ratingAvg,
            int reviewCount,
            long ratingRevision,
            Instant calculatedAt) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put(targetIdField, targetId.toString());
        data.put("ratingAvg", ratingAvg);
        data.put("reviewCount", reviewCount);
        data.put("ratingRevision", ratingRevision);
        data.put("calculatedAt", calculatedAt.toString());

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString());
        envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, eventType);
        envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, calculatedAt.toString());
        envelope.put(DomainEventContracts.FIELD_PRODUCER, "review-service");
        envelope.put(DomainEventContracts.FIELD_DATA, data);
        return objectMapper.writeValueAsString(envelope);
    }

    private ReviewRatingAggregateEntity lockOrCreateAggregate(String targetType, UUID targetId, Instant now) {
        var existing = aggregateRepository.findForUpdate(targetType, targetId);
        if (existing.isPresent()) {
            return existing.get();
        }
        try {
            requiresNewTx.executeWithoutResult(status -> {
                var key = new AggregateKey(targetType, targetId);
                if (!aggregateRepository.existsById(key)) {
                    aggregateRepository.saveAndFlush(ReviewRatingAggregateEntity.builder()
                            .id(key)
                            .revision(0L)
                            .ratingAvg(0.0)
                            .reviewCount(0)
                            .calculatedAt(now)
                            .build());
                }
            });
        } catch (DataIntegrityViolationException ignored) {
            // Concurrent transaction inserted the aggregate row first; lock it below.
        }
        return aggregateRepository.findForUpdate(targetType, targetId)
                .orElseThrow(() -> new IllegalStateException(
                        "Failed to lock review_rating_aggregates row for " + targetType + ":" + targetId));
    }

    private record AggregateResult(double ratingAvg, int reviewCount, long revision, Instant calculatedAt) {
    }
}
