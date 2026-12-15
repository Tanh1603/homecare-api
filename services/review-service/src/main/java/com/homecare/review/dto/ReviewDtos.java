package com.homecare.review.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class ReviewDtos {

    public record CreateServiceReviewRequest(
            @NotNull UUID bookingId,
            UUID providerId,
            @Min(1) @Max(5) int rating,
            @NotBlank @Size(max = 1500) String comment) {
    }

    public record CreateProductReviewRequest(
            @NotNull UUID orderLineId,
            @Min(1) @Max(5) int rating,
            @NotBlank @Size(max = 1500) String comment) {
    }

    public record UpdateReviewRequest(
            @Min(1) @Max(5) Integer rating,
            @Size(max = 1500) String comment) {
    }

    public record ReviewResponse(
            UUID id,
            String authorProfileId,
            String authorName,
            String targetType,
            UUID sourceId,
            UUID targetId,
            int rating,
            String comment,
            String status,
            int editCount,
            Instant editedAt,
            Instant editableUntil,
            Long version,
            Instant createdAt,
            Instant updatedAt) {}

    /**
     * Public/Organization review view omitting sensitive authorProfileId and admin moderation metadata.
     */
    public record PublicReviewResponse(
            UUID id,
            String authorName,
            String targetType,
            UUID targetId,
            int rating,
            String comment,
            boolean verified,
            int editCount,
            Instant editedAt,
            Instant createdAt,
            Instant updatedAt) {}

    public record RatingSummaryResponse(
            String targetType,
            UUID targetId,
            double ratingAvg,
            int reviewCount,
            Map<String, Long> distribution) {}

    public record ServiceReviewEligibilityResponse(
            boolean eligible,
            String reasonCode,
            Instant acceptedAt,
            Instant reviewDeadlineAt,
            ReviewResponse existingReview) {
    }

    public record AdminReviewResponse(
            UUID id,
            UUID bookingId,
            UUID providerId,
            String authorProfileId,
            String authorName,
            int rating,
            String comment,
            String status,
            int editCount,
            Instant editedAt,
            String hiddenReason,
            String hiddenBy,
            Instant hiddenAt,
            String restoredBy,
            Instant restoredAt,
            String restoreNote,
            Long version,
            Instant createdAt,
            Instant updatedAt) {
    }

    public record AdminHideReviewRequest(
            @NotBlank @Size(min = 5, max = 1000) String reason) {
    }

    public record AdminRestoreReviewRequest(
            @Size(max = 1000) String note) {
    }

    public record AdminResyncRatingRequest(
            UUID providerId,
            List<UUID> providerIds) {
        public AdminResyncRatingRequest(UUID providerId) {
            this(providerId, null);
        }
    }

    public record AdminResyncProductRatingRequest(
            UUID productId,
            List<UUID> productIds) {
    }

    public record ProviderRatingSnapshot(
            UUID providerId,
            double ratingAvg,
            int reviewCount,
            long ratingRevision,
            Instant calculatedAt) {
        public ProviderRatingSnapshot(UUID providerId, double ratingAvg, int reviewCount, Instant calculatedAt) {
            this(providerId, ratingAvg, reviewCount, 0L, calculatedAt);
        }
    }

    public record ProductRatingSnapshot(
            UUID productId,
            double ratingAvg,
            int reviewCount,
            long ratingRevision,
            Instant calculatedAt) {
    }

    public record AdminResyncRatingResponse(
            int resyncedProviders,
            List<ProviderRatingSnapshot> snapshots,
            int outboxEnqueued,
            String deliveryStatus) {
        public AdminResyncRatingResponse(int resyncedProviders, List<ProviderRatingSnapshot> snapshots) {
            this(resyncedProviders, snapshots, snapshots != null ? snapshots.size() : 0, "ENQUEUED_FOR_ASYNC_SYNC");
        }
    }

    public record AdminResyncProductRatingResponse(
            int resyncedProducts,
            List<ProductRatingSnapshot> snapshots,
            int outboxEnqueued,
            String deliveryStatus) {
    }
}
