package com.homecare.commerce.client;

import com.homecare.commerce.entity.CommerceOutboxEventEntity;
import com.homecare.commerce.entity.MerchantEntity;
import com.homecare.commerce.entity.ProductEntity;
import com.homecare.commerce.entity.RefundOperationEntity;
import com.homecare.commerce.repository.CommerceOutboxEventRepository;
import com.homecare.common.config.HomecareSecurityProperties;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.ActorContext;
import com.homecare.common.storage.MediaEventPayloads;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.grpc.client.MediaInternalClient;
import com.homecare.media.v1.ListStaleReservationsResponse;
import com.homecare.media.v1.MediaInternalServiceGrpc.MediaInternalServiceBlockingStub;
import com.homecare.media.v1.ReserveMediaResponse;
import com.homecare.media.v1.StaleReservationInfo;
import io.grpc.StatusRuntimeException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.devh.boot.grpc.client.inject.GrpcClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

@Component
public class CommerceMediaAdapter {

    public static final String SERVICE_NAME = "commerce-service";
    private static final Logger log = LoggerFactory.getLogger(CommerceMediaAdapter.class);

    private final CommerceOutboxEventRepository outboxRepository;
    private final ObjectMapper objectMapper;
    private final HomecareSecurityProperties securityProperties;

    @GrpcClient("mediaService")
    private MediaInternalServiceBlockingStub mediaStub;

    private MediaInternalClient overrideClient;

    public CommerceMediaAdapter(
            CommerceOutboxEventRepository outboxRepository,
            ObjectMapper objectMapper,
            HomecareSecurityProperties securityProperties) {
        this.outboxRepository = outboxRepository;
        this.objectMapper = objectMapper;
        this.securityProperties = securityProperties;
    }

    public void overrideClientForTest(MediaInternalClient mediaClient) {
        this.overrideClient = mediaClient;
    }

    /**
     * Reserves a newly confirmed product image, sets its immutable public URL,
     * and schedules any previous replaceable image for deletion ONLY upon ACID commit.
     */
    public void attachOrReplaceProductImage(
            ActorContext actor,
            MerchantEntity merchant,
            ProductEntity item,
            UUID newMediaId,
            Instant now) {
        if (newMediaId == null || newMediaId.equals(item.getImageMediaId())) {
            return;
        }
        UUID previousMediaId = item.getImageMediaId();
        MediaInternalClient client = currentClientOrNull();
        if (client == null) {
            throw new DomainException(CommonErrorCode.INTERNAL_ERROR, "Media service gRPC client is unavailable.");
        }
        UUID reservationId = UUID.randomUUID();
        ReserveMediaResponse reserved;
        try {
            reserved = client.reserveMedia(
                    reservationId,
                    List.of(newMediaId),
                    actor != null ? actor.userId() : "",
                    merchant.getOrganizationId(),
                    MediaPurpose.PUBLIC_IMAGE.name(),
                    SERVICE_NAME,
                    "PRODUCT",
                    item.getId().toString());
        } catch (StatusRuntimeException ex) {
            throw translateGrpcError(ex);
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) {
                        try {
                            client.abortReservation(reservationId, List.of(newMediaId), "commerce_tx_rolled_back");
                        } catch (Exception ex) {
                            log.warn("Best-effort abortReservation failed for {}: {}", reservationId, ex.getMessage());
                        }
                    }
                }
            });
        }

        item.setImageMediaId(newMediaId);
        if (reserved.getItemsCount() > 0 && !reserved.getItems(0).getPublicUrl().isBlank()) {
            item.setImageUrl(reserved.getItems(0).getPublicUrl());
        }

        List<UUID> replacedIds = previousMediaId != null ? List.of(previousMediaId) : List.of();
        Map<String, Object> envelope = MediaEventPayloads.mediaAttachedEnvelope(
                reservationId,
                reservationId,
                List.of(newMediaId),
                SERVICE_NAME,
                "PRODUCT",
                item.getId().toString(),
                replacedIds,
                now);
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize commerce media.attached.v1 payload", ex);
        }
        outboxRepository.save(CommerceOutboxEventEntity.builder()
                .id(reservationId)
                .aggregateType("PRODUCT")
                .aggregateId(item.getId())
                .eventType(DomainEventContracts.MEDIA_ATTACHED)
                .routingKey(DomainEventContracts.MEDIA_ATTACHED)
                .payloadJson(json)
                .status(EntityStatus.PENDING.name())
                .retryCount(0)
                .nextAttemptAt(now)
                .createdAt(now)
                .build());
    }

    /**
     * Reserves immutable PRIVATE_EVIDENCE proof for a manual refund confirmation.
     * Media service enforces purpose=PRIVATE_EVIDENCE, confirmed status, ownership and tenant isolation.
     */
    public void attachRefundProofEvidence(
            ActorContext actor,
            MerchantEntity merchant,
            RefundOperationEntity refundOp,
            UUID proofMediaId,
            Instant now) {
        if (proofMediaId == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "proofMediaId is required.");
        }
        MediaInternalClient client = currentClientOrNull();
        if (client == null) {
            throw new DomainException(CommonErrorCode.INTERNAL_ERROR, "Media service gRPC client is unavailable.");
        }
        UUID reservationId = UUID.randomUUID();
        UUID orgId = merchant != null ? merchant.getOrganizationId() : (actor != null ? actor.organizationId() : null);
        ReserveMediaResponse reserved;
        try {
            reserved = client.reserveMedia(
                    reservationId,
                    List.of(proofMediaId),
                    actor != null ? actor.userId() : "",
                    orgId,
                    MediaPurpose.PRIVATE_EVIDENCE.name(),
                    SERVICE_NAME,
                    "REFUND_OPERATION",
                    refundOp.getId().toString());
        } catch (StatusRuntimeException ex) {
            throw translateGrpcError(ex);
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) {
                        try {
                            client.abortReservation(reservationId, List.of(proofMediaId), "commerce_refund_tx_rolled_back");
                        } catch (Exception ex) {
                            log.warn("Best-effort abortReservation failed for refund {}: {}", reservationId, ex.getMessage());
                        }
                    }
                }
            });
        }

        refundOp.setProofMediaId(proofMediaId);
        if (reserved.getItemsCount() > 0 && !reserved.getItems(0).getObjectKey().isBlank()) {
            refundOp.setProofObjectKey(reserved.getItems(0).getObjectKey());
        } else {
            refundOp.setProofObjectKey(proofMediaId.toString());
        }

        Map<String, Object> envelope = MediaEventPayloads.mediaAttachedEnvelope(
                reservationId,
                reservationId,
                List.of(proofMediaId),
                SERVICE_NAME,
                "REFUND_OPERATION",
                refundOp.getId().toString(),
                List.of(),
                now);
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize commerce refund media.attached.v1 payload", ex);
        }
        outboxRepository.save(CommerceOutboxEventEntity.builder()
                .id(reservationId)
                .aggregateType("REFUND_OPERATION")
                .aggregateId(refundOp.getId())
                .eventType(DomainEventContracts.MEDIA_ATTACHED)
                .routingKey(DomainEventContracts.MEDIA_ATTACHED)
                .payloadJson(json)
                .status(EntityStatus.PENDING.name())
                .retryCount(0)
                .nextAttemptAt(now)
                .createdAt(now)
                .build());
    }

    @Scheduled(fixedDelayString = "${homecare.media.reconcile-poll-ms}")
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
            log.debug("Skipped commerce stale-media reconciliation sweep: {}", ex.getMessage());
        }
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
