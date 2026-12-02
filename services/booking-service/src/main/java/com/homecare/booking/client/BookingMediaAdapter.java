package com.homecare.booking.client;

import com.homecare.booking.entity.BookingOutboxEventEntity;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.booking.service.WorkEvidenceStoragePort;
import com.homecare.common.config.HomecareSecurityProperties;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.storage.MediaEventPayloads;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.common.storage.SupabaseStorageClient;
import com.homecare.grpc.client.MediaInternalClient;
import com.homecare.media.v1.GetMediaBatchResponse;
import com.homecare.media.v1.IngestDirectUploadResponse;
import com.homecare.media.v1.ListStaleReservationsResponse;
import com.homecare.media.v1.MediaInternalServiceGrpc.MediaInternalServiceBlockingStub;
import com.homecare.media.v1.MediaItemSummary;
import com.homecare.media.v1.StaleReservationInfo;
import io.grpc.StatusRuntimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.devh.boot.grpc.client.inject.GrpcClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

@Component
public class BookingMediaAdapter implements WorkEvidenceStoragePort {

    public static final String SERVICE_NAME = "booking-service";
    private static final Logger log = LoggerFactory.getLogger(BookingMediaAdapter.class);

    private final BookingOutboxEventRepository outboxRepository;
    private final ObjectMapper objectMapper;
    private final HomecareSecurityProperties securityProperties;
    private final boolean localFallbackEnabled;

    @GrpcClient("mediaService")
    private MediaInternalServiceBlockingStub mediaStub;

    private MediaInternalClient overrideClient;

    @Autowired
    public BookingMediaAdapter(
            BookingOutboxEventRepository outboxRepository,
            ObjectMapper objectMapper,
            HomecareSecurityProperties securityProperties,
            @Value("${homecare.media.local-fallback-enabled:false}") boolean localFallbackEnabled) {
        this.outboxRepository = outboxRepository;
        this.objectMapper = objectMapper;
        this.securityProperties = securityProperties;
        this.localFallbackEnabled = localFallbackEnabled;
    }

    BookingMediaAdapter(
            MediaInternalClient mediaClient,
            BookingOutboxEventRepository outboxRepository,
            ObjectMapper objectMapper,
            HomecareSecurityProperties securityProperties,
            boolean localFallbackEnabled) {
        this(outboxRepository, objectMapper, securityProperties, localFallbackEnabled);
        this.overrideClient = mediaClient;
    }

    @Override
    public StoredObject upload(UUID bookingId, String originalFilename, String contentType, byte[] bytes) {
        return uploadForUser(
                bookingId,
                "system",
                MediaPurpose.BOOKING_WORK_EVIDENCE.name(),
                originalFilename,
                contentType,
                bytes);
    }

    @Override
    public StoredObject uploadForUser(
            UUID bookingId,
            String uploaderUserId,
            String purpose,
            String originalFilename,
            String contentType,
            byte[] bytes) {
        if (localFallbackEnabled && overrideClient == null) {
            String ext = SupabaseStorageClient.resolveExtension(contentType, originalFilename);
            return new StoredObject("booking-work-evidence", "bookings/" + bookingId + "/" + UUID.randomUUID() + ext);
        }
        try {
            IngestDirectUploadResponse response = requireClient().ingestDirectUpload(
                    uploaderUserId,
                    null,
                    purpose,
                    originalFilename,
                    contentType,
                    bytes);
            MediaItemSummary item = response.getItem();
            UUID mediaId = item.getMediaId().isBlank() ? null : UUID.fromString(item.getMediaId());
            return new StoredObject(item.getBucket(), item.getObjectKey(), mediaId);
        } catch (StatusRuntimeException ex) {
            throw translateGrpcError(ex);
        }
    }

    @Override
    public String createSignedUrl(String bucket, String objectKey, int expiresInSeconds) {
        return createSignedUrlForMedia(null, bucket, objectKey, expiresInSeconds);
    }

    @Override
    public String createSignedUrlForMedia(
            UUID mediaId, String fallbackBucket, String fallbackObjectKey, int expiresInSeconds) {
        if (mediaId != null) {
            if (localFallbackEnabled && overrideClient == null) {
                return "/api/v1/bookings/work-evidence/local/" + fallbackObjectKey;
            }
            try {
                return requireClient().getSignedReadUrl(mediaId, expiresInSeconds);
            } catch (StatusRuntimeException ex) {
                log.warn("Failed to resolve signed read URL via media-service for {}: {}", mediaId, ex.getMessage());
                return null;
            }
        }
        // Historical compatibility path for legacy rows created before media_id existed.
        if (fallbackObjectKey == null || fallbackObjectKey.isBlank()) {
            return null;
        }
        if (fallbackObjectKey.startsWith("http://") || fallbackObjectKey.startsWith("https://")) {
            return fallbackObjectKey;
        }
        return "/api/v1/bookings/work-evidence/local/" + fallbackObjectKey;
    }

    @Override
    public StoredObject lookupConfirmedMedia(UUID mediaId) {
        if (mediaId == null || (localFallbackEnabled && overrideClient == null)) {
            return null;
        }
        try {
            GetMediaBatchResponse batch = requireClient().getMediaBatch(List.of(mediaId));
            if (batch.getItemsCount() == 0) {
                return null;
            }
            MediaItemSummary item = batch.getItems(0);
            return new StoredObject(item.getBucket(), item.getObjectKey(), UUID.fromString(item.getMediaId()));
        } catch (StatusRuntimeException ex) {
            throw translateGrpcError(ex);
        }
    }

    @Override
    public void reserveAndEnqueueAttached(
            String uploaderUserId,
            UUID organizationId,
            String purpose,
            String entityType,
            UUID entityId,
            List<UUID> mediaIds,
            Instant now) {
        if (mediaIds == null || mediaIds.isEmpty()) {
            return;
        }
        List<UUID> nonNullIds = mediaIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (nonNullIds.isEmpty() || (localFallbackEnabled && overrideClient == null)) {
            return;
        }
        MediaInternalClient client = requireClient();
        UUID reservationId = UUID.randomUUID();
        try {
            client.reserveMedia(
                    reservationId,
                    nonNullIds,
                    uploaderUserId,
                    organizationId,
                    purpose,
                    SERVICE_NAME,
                    entityType,
                    entityId.toString());
        } catch (StatusRuntimeException ex) {
            throw translateGrpcError(ex);
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) {
                        abortReservationBestEffort(client, reservationId, nonNullIds);
                    }
                }
            });
        }

        Map<String, Object> envelope = MediaEventPayloads.mediaAttachedEnvelope(
                reservationId,
                reservationId,
                nonNullIds,
                SERVICE_NAME,
                entityType,
                entityId.toString(),
                List.of(),
                now);
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize booking media.attached.v1 payload", ex);
        }
        outboxRepository.save(BookingOutboxEventEntity.builder()
                .id(reservationId)
                .aggregateType(entityType)
                .aggregateId(entityId)
                .eventType(DomainEventContracts.MEDIA_ATTACHED)
                .routingKey(DomainEventContracts.MEDIA_ATTACHED)
                .payloadJson(json)
                .status(EntityStatus.PENDING.name())
                .retryCount(0)
                .nextAttemptAt(now)
                .createdAt(now)
                .build());
    }

    @Override
    public void reserveRawEvidenceRefs(
            String uploaderUserId,
            UUID organizationId,
            String purpose,
            String entityType,
            UUID entityId,
            String rawRefs,
            Instant now) {
        if (rawRefs == null || rawRefs.isBlank()) {
            return;
        }
        List<UUID> ids = new ArrayList<>(MediaEventPayloads.extractMediaIdsFromRefs(rawRefs));
        try {
            ids.add(UUID.fromString(rawRefs.trim()));
        } catch (IllegalArgumentException ignored) {
            // Legacy URL or non-UUID ref string; preserve untouched without media-service call.
        }
        if (!ids.isEmpty()) {
            reserveAndEnqueueAttached(uploaderUserId, organizationId, purpose, entityType, entityId, ids, now);
        }
    }

    @Scheduled(fixedDelayString = "${homecare.media.reconcile-poll-ms:300000}")
    public void reconcileStaleReservations() {
        MediaInternalClient client = currentClientOrNull();
        if (client == null || localFallbackEnabled) {
            return;
        }
        try {
            ListStaleReservationsResponse response = client.listStaleReservations(SERVICE_NAME, 100);
            for (StaleReservationInfo info : response.getReservationsList()) {
                UUID reservationId = UUID.fromString(info.getReservationId());
                boolean committed = outboxRepository.existsById(reservationId);
                client.resolveReservation(
                        reservationId,
                        committed ? "COMMITTED" : "NOT_COMMITTED",
                        SERVICE_NAME,
                        info.getOwnerEntityType(),
                        info.getOwnerEntityId(),
                        List.of());
            }
        } catch (Exception ex) {
            log.debug("Skipped booking stale-media reconciliation sweep: {}", ex.getMessage());
        }
    }

    private void abortReservationBestEffort(MediaInternalClient client, UUID reservationId, List<UUID> mediaIds) {
        try {
            client.abortReservation(reservationId, mediaIds, "booking_tx_rolled_back");
        } catch (Exception ex) {
            log.warn("Best-effort abortReservation failed for {}: {}", reservationId, ex.getMessage());
        }
    }

    private MediaInternalClient requireClient() {
        MediaInternalClient client = currentClientOrNull();
        if (client == null) {
            throw new DomainException(CommonErrorCode.INTERNAL_ERROR, "Media service gRPC client is unavailable.");
        }
        return client;
    }

    private MediaInternalClient currentClientOrNull() {
        if (overrideClient != null) {
            return overrideClient;
        }
        if (mediaStub == null) {
            return null;
        }
        return new MediaInternalClient(mediaStub, securityProperties.getInternal().getWorkloadToken());
    }

    private static DomainException translateGrpcError(StatusRuntimeException ex) {
        String description = ex.getStatus().getDescription() != null
                ? ex.getStatus().getDescription()
                : ex.getMessage();
        return switch (ex.getStatus().getCode()) {
            case NOT_FOUND -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, description);
            case PERMISSION_DENIED -> new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, description);
            case INVALID_ARGUMENT -> new DomainException(CommonErrorCode.VALIDATION_FAILED, description);
            case FAILED_PRECONDITION -> new DomainException(CommonErrorCode.CONFLICT, description);
            default -> new DomainException(CommonErrorCode.MEMBERSHIP_UNAVAILABLE, "Media service unavailable: " + description);
        };
    }
}
