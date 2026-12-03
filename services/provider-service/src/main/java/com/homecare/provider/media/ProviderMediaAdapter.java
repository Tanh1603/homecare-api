package com.homecare.provider.media;

import com.homecare.common.config.HomecareSecurityProperties;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.storage.MediaEventPayloads;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.grpc.client.MediaInternalClient;
import com.homecare.media.v1.GetMediaBatchResponse;
import com.homecare.media.v1.ListStaleReservationsResponse;
import com.homecare.media.v1.MediaInternalServiceGrpc.MediaInternalServiceBlockingStub;
import com.homecare.media.v1.MediaItemSummary;
import com.homecare.media.v1.ReserveMediaResponse;
import com.homecare.media.v1.StaleReservationInfo;
import com.homecare.provider.organization.entity.ProviderOutboxEventEntity;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import io.grpc.StatusRuntimeException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.devh.boot.grpc.client.inject.GrpcClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

@Component
public class ProviderMediaAdapter {

    public static final String SERVICE_NAME = "provider-service";
    private static final Logger log = LoggerFactory.getLogger(ProviderMediaAdapter.class);

    private final ProviderOutboxEventRepository outboxRepository;
    private final ObjectMapper objectMapper;
    private final HomecareSecurityProperties securityProperties;

    @GrpcClient("mediaService")
    private MediaInternalServiceBlockingStub mediaStub;

    private MediaInternalClient overrideClient;

    @Autowired
    public ProviderMediaAdapter(
            ProviderOutboxEventRepository outboxRepository,
            ObjectMapper objectMapper,
            HomecareSecurityProperties securityProperties) {
        this.outboxRepository = outboxRepository;
        this.objectMapper = objectMapper;
        this.securityProperties = securityProperties;
    }

    ProviderMediaAdapter(
            MediaInternalClient mediaClient,
            ProviderOutboxEventRepository outboxRepository,
            ObjectMapper objectMapper,
            HomecareSecurityProperties securityProperties) {
        this(outboxRepository, objectMapper, securityProperties);
        this.overrideClient = mediaClient;
    }

    /**
     * Reserves any `mediaId`-bearing references via media-service and records `media.attached.v1`
     * with `outboxEvent.id = reservationId` in the active ACID transaction.
     * Legacy refs lacking `mediaId` are left untouched for historical compatibility.
     */
    public void reserveAndEnqueueAttached(
            String uploaderUserId,
            UUID organizationId,
            MediaPurpose purpose,
            String entityType,
            UUID entityId,
            String rawEvidenceRefs,
            Instant now) {
        List<UUID> mediaIds = MediaEventPayloads.extractMediaIdsFromRefs(rawEvidenceRefs);
        reserveMediaIdsAndEnqueueAttached(uploaderUserId, organizationId, purpose, entityType, entityId, mediaIds, now);
    }

    public void reserveMediaIdsAndEnqueueAttached(
            String uploaderUserId,
            UUID organizationId,
            MediaPurpose purpose,
            String entityType,
            UUID entityId,
            List<UUID> mediaIds,
            Instant now) {
        reserveMediaIdsAndEnqueueAttached(
                uploaderUserId, organizationId, purpose, entityType, entityId, mediaIds, List.of(), now);
    }

    public record AuthoritativeMediaItem(
            UUID mediaId,
            String bucket,
            String objectKey,
            String fileName,
            String contentType,
            Long fileSize,
            String publicUrl,
            String purpose,
            String status,
            String ownerService,
            String ownerEntityType,
            String ownerEntityId,
            String uploaderUserId,
            UUID organizationId) {}

    public List<String> reserveMediaIdsAndEnqueueAttached(
            String uploaderUserId,
            UUID organizationId,
            MediaPurpose purpose,
            String entityType,
            UUID entityId,
            List<UUID> mediaIds,
            List<UUID> replacedMediaIds,
            Instant now) {
        return reserveMediaIdsWithMetadata(
                uploaderUserId, organizationId, purpose, entityType, entityId, mediaIds, replacedMediaIds, now)
                .stream()
                .map(AuthoritativeMediaItem::publicUrl)
                .filter(url -> url != null && !url.isBlank())
                .toList();
    }

    public List<AuthoritativeMediaItem> reserveMediaIdsWithMetadata(
            String uploaderUserId,
            UUID organizationId,
            MediaPurpose purpose,
            String entityType,
            UUID entityId,
            List<UUID> mediaIds,
            List<UUID> replacedMediaIds,
            Instant now) {
        if (mediaIds == null || mediaIds.isEmpty()) {
            return List.of();
        }
        MediaInternalClient client = requireClient();
        UUID reservationId = UUID.randomUUID();
        ReserveMediaResponse response;
        try {
            response = client.reserveMedia(
                    reservationId,
                    mediaIds,
                    uploaderUserId,
                    organizationId,
                    purpose.name(),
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
                        abortReservationBestEffort(client, reservationId, mediaIds);
                    }
                }
            });
        }

        List<UUID> replaced = replacedMediaIds == null ? List.of() : replacedMediaIds;
        Map<String, Object> envelope = MediaEventPayloads.mediaAttachedEnvelope(
                reservationId,
                reservationId,
                mediaIds,
                SERVICE_NAME,
                entityType,
                entityId.toString(),
                replaced,
                now);
        saveOutboxEvent(reservationId, entityType, entityId, DomainEventContracts.MEDIA_ATTACHED, envelope, now);
        return response == null
                ? List.of()
                : response.getItemsList().stream().map(ProviderMediaAdapter::toAuthoritativeItem).toList();
    }

    public List<AuthoritativeMediaItem> getMediaBatch(List<UUID> mediaIds) {
        if (mediaIds == null || mediaIds.isEmpty()) {
            return List.of();
        }
        try {
            GetMediaBatchResponse response = requireClient().getMediaBatch(mediaIds);
            return response == null
                    ? List.of()
                    : response.getItemsList().stream().map(ProviderMediaAdapter::toAuthoritativeItem).toList();
        } catch (StatusRuntimeException ex) {
            throw translateGrpcError(ex);
        }
    }

    private static AuthoritativeMediaItem toAuthoritativeItem(MediaItemSummary item) {
        UUID mediaId = UUID.fromString(item.getMediaId());
        UUID orgId = item.getOrganizationId().isBlank() ? null : UUID.fromString(item.getOrganizationId());
        return new AuthoritativeMediaItem(
                mediaId,
                blankToNull(item.getBucket()),
                blankToNull(item.getObjectKey()),
                blankToNull(item.getOriginalFileName()),
                blankToNull(item.getContentType()),
                item.getSizeBytes() > 0 ? item.getSizeBytes() : null,
                blankToNull(item.getPublicUrl()),
                blankToNull(item.getPurpose()),
                blankToNull(item.getStatus()),
                blankToNull(item.getOwnerService()),
                blankToNull(item.getOwnerEntityType()),
                blankToNull(item.getOwnerEntityId()),
                blankToNull(item.getUploaderUserId()),
                orgId);
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    public void enqueueDetached(
            String entityType,
            UUID entityId,
            List<UUID> mediaIds,
            Instant now) {
        if (mediaIds == null || mediaIds.isEmpty()) {
            return;
        }
        UUID eventId = UUID.randomUUID();
        Map<String, Object> data = Map.of(
                "mediaIds", mediaIds.stream().map(UUID::toString).toList(),
                "ownerService", SERVICE_NAME,
                "ownerEntityType", entityType,
                "ownerEntityId", entityId.toString());
        Map<String, Object> envelope = MediaEventPayloads.wrapEnvelope(
                eventId, DomainEventContracts.MEDIA_DETACHED, SERVICE_NAME, now, data);
        saveOutboxEvent(eventId, entityType, entityId, DomainEventContracts.MEDIA_DETACHED, envelope, now);
    }

    private void saveOutboxEvent(
            UUID eventId,
            String entityType,
            UUID entityId,
            String eventType,
            Map<String, Object> envelope,
            Instant now) {
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize " + eventType + " payload", ex);
        }
        outboxRepository.save(ProviderOutboxEventEntity.builder()
                .id(eventId)
                .aggregateType(entityType)
                .aggregateId(entityId)
                .eventType(eventType)
                .routingKey(eventType)
                .payloadJson(json)
                .status(EntityStatus.PENDING.name())
                .retryCount(0)
                .nextAttemptAt(now)
                .createdAt(now)
                .build());
    }

    public String getSignedReadUrl(UUID mediaId, int expiresInSeconds) {
        try {
            return requireClient().getSignedReadUrl(mediaId, expiresInSeconds);
        } catch (StatusRuntimeException ex) {
            throw translateGrpcError(ex);
        }
    }

    @Scheduled(fixedDelayString = "${homecare.media.reconcile-poll-ms:300000}")
    public void reconcileStaleReservations() {
        MediaInternalClient client = currentClientOrNull();
        if (client == null) {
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
            log.debug("Skipped provider stale-media reconciliation sweep: {}", ex.getMessage());
        }
    }

    private void abortReservationBestEffort(MediaInternalClient client, UUID reservationId, List<UUID> mediaIds) {
        try {
            client.abortReservation(reservationId, mediaIds, "provider_tx_rolled_back");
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
