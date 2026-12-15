package com.homecare.commerce.service;

import java.time.Instant;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.homecare.commerce.repository.ProductRepository;
import com.homecare.common.event.DomainEventContracts;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.ObjectMapper;

/**
 * Applies monotonic Product rating aggregate updates emitted by review-service.
 */
@Component
@RequiredArgsConstructor
public class ProductReviewRatingConsumer {

    private static final Logger log = LoggerFactory.getLogger(ProductReviewRatingConsumer.class);
    public static final String QUEUE = "commerce.review.product.rating.q";

    private final ProductRepository productRepository;
    private final ObjectMapper objectMapper;

    @RabbitListener(queues = QUEUE)
    @Transactional
    public void onProductReviewRatingUpdated(String payloadJson) {
        try {
            var root = objectMapper.readTree(payloadJson);
            String eventType = root.path(DomainEventContracts.FIELD_EVENT_TYPE).asString("");
            if (!DomainEventContracts.REVIEW_PRODUCT_RATING_UPDATED.equals(eventType)) {
                return;
            }
            var data = root.path(DomainEventContracts.FIELD_DATA);
            String productIdRaw = data.path("productId").asString(null);
            String calculatedAtRaw = data.path("calculatedAt").asString(null);
            if (productIdRaw == null || productIdRaw.isBlank()
                    || calculatedAtRaw == null || calculatedAtRaw.isBlank()) {
                return;
            }
            UUID productId = UUID.fromString(productIdRaw);
            Instant calculatedAt = Instant.parse(calculatedAtRaw);
            double ratingAvg = Math.max(0.0, Math.min(5.0, data.path("ratingAvg").asDouble(0.0)));
            int reviewCount = Math.max(0, data.path("reviewCount").asInt(0));
            long ratingRevision = Math.max(0L, data.path("ratingRevision").asLong(0L));
            int updatedRows = productRepository.updateRatingIfNewer(
                    productId, ratingAvg, reviewCount, ratingRevision, calculatedAt);
            log.debug("Processed {} for product {} (avg={}, count={}, rev={}, updatedRows={})",
                    eventType, productId, ratingAvg, reviewCount, ratingRevision, updatedRows);
        } catch (IllegalArgumentException ex) {
            log.warn("Ignoring malformed product review rating payload: {}", ex.getMessage());
        } catch (Exception ex) {
            log.warn("Failed to process {} payload: {}", DomainEventContracts.REVIEW_PRODUCT_RATING_UPDATED, ex.getMessage());
            throw new IllegalStateException("Failed to process product review rating sync", ex);
        }
    }
}
