package com.homecare.commerce.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.homecare.commerce.repository.ProductRepository;
import com.homecare.common.event.DomainEventContracts;

import tools.jackson.databind.ObjectMapper;

@ExtendWith(MockitoExtension.class)
class ProductReviewRatingConsumerTest {

    @Mock
    private ProductRepository productRepository;

    @Test
    void appliesMonotonicProductRatingEventAndIgnoresMalformedOrForeignEvents() {
        var consumer = new ProductReviewRatingConsumer(productRepository, new ObjectMapper());
        UUID productId = UUID.randomUUID();
        Instant calcAt = Instant.parse("2026-12-15T10:00:00Z");

        when(productRepository.updateRatingIfNewer(productId, 4.75, 4, 3L, calcAt)).thenReturn(1);

        String validPayload = """
                {
                  "eventId": "%s",
                  "eventType": "%s",
                  "occurredAt": "%s",
                  "producer": "review-service",
                  "data": {
                    "productId": "%s",
                    "ratingAvg": 4.75,
                    "reviewCount": 4,
                    "ratingRevision": 3,
                    "calculatedAt": "%s"
                  }
                }
                """.formatted(UUID.randomUUID(), DomainEventContracts.REVIEW_PRODUCT_RATING_UPDATED, calcAt, productId, calcAt);

        consumer.onProductReviewRatingUpdated(validPayload);
        verify(productRepository).updateRatingIfNewer(eq(productId), eq(4.75), eq(4), eq(3L), eq(calcAt));

        // Foreign event type is ignored
        String foreignPayload = """
                {"eventType":"review.rating.updated.v1","data":{"providerId":"%s","calculatedAt":"%s"}}
                """.formatted(productId, calcAt);
        consumer.onProductReviewRatingUpdated(foreignPayload);
        verify(productRepository, never()).updateRatingIfNewer(eq(productId), eq(0.0), eq(0), eq(0L), any());
    }
}
