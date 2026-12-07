package com.homecare.media.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class MediaDtos {

    public record InitUploadRequest(
            @NotBlank @Size(max = 64) String purpose,
            @NotBlank @Size(max = 255) String fileName,
            @NotBlank @Size(max = 100) String contentType,
            @Positive Long expectedSizeBytes,
            UUID organizationId) {
    }

    public record InitUploadResponse(
            UUID mediaId,
            String purpose,
            String visibility,
            boolean immutable,
            String bucket,
            String objectKey,
            String uploadUrl,
            String method,
            int expiresInSeconds,
            Instant uploadUrlExpiresAt,
            Instant sessionExpiresAt,
            boolean localFallback) {
    }

    public record MediaAssetResponse(
            UUID mediaId,
            String purpose,
            String visibility,
            boolean immutable,
            String status,
            String bucket,
            String objectKey,
            String publicUrl,
            String originalFileName,
            String contentType,
            Long sizeBytes,
            String sha256,
            String ownerService,
            String ownerEntityType,
            String ownerEntityId,
            Instant expiresAt,
            Instant createdAt,
            Instant updatedAt) {
    }

    public record MediaReadUrlResponse(
            UUID mediaId,
            String readUrl,
            int expiresInSeconds,
            boolean publicAsset) {
    }

    public record ReconcileOrphansResponse(
            boolean dryRun,
            long expiredPendingFound,
            long expiredVerifiedFound,
            long staleReservationsHeld,
            long deleteEligibleFound,
            long expiredPendingTransitioned,
            long expiredVerifiedTransitioned,
            long staleReservationsMarked,
            long deleteQueued,
            int deletedSucceeded,
            int deleteFailedRetryScheduled) {
    }
}
