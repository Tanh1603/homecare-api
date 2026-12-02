package com.homecare.booking.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface WorkEvidenceStoragePort {
    record StoredObject(String bucket, String objectKey, UUID mediaId) {
        public StoredObject(String bucket, String objectKey) {
            this(bucket, objectKey, null);
        }
    }

    StoredObject upload(UUID bookingId, String originalFilename, String contentType, byte[] bytes);

    String createSignedUrl(String bucket, String objectKey, int expiresInSeconds);

    default StoredObject uploadForUser(
            UUID bookingId,
            String uploaderUserId,
            String purpose,
            String originalFilename,
            String contentType,
            byte[] bytes) {
        return upload(bookingId, originalFilename, contentType, bytes);
    }

    default String createSignedUrlForMedia(
            UUID mediaId, String fallbackBucket, String fallbackObjectKey, int expiresInSeconds) {
        return createSignedUrl(fallbackBucket, fallbackObjectKey, expiresInSeconds);
    }

    default StoredObject lookupConfirmedMedia(UUID mediaId) {
        return null;
    }

    default void reserveAndEnqueueAttached(
            String uploaderUserId,
            UUID organizationId,
            String purpose,
            String entityType,
            UUID entityId,
            List<UUID> mediaIds,
            Instant now) {
    }

    default void reserveRawEvidenceRefs(
            String uploaderUserId,
            UUID organizationId,
            String purpose,
            String entityType,
            UUID entityId,
            String rawRefs,
            Instant now) {
    }
}
