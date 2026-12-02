package com.homecare.household.client;

import com.homecare.common.config.HomecareSecurityProperties;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.ActorContext;
import com.homecare.common.storage.MediaEventPayloads;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.grpc.client.MediaInternalClient;
import com.homecare.household.entity.HouseholdOutboxEvent;
import com.homecare.household.repository.HouseholdOutboxEventRepository;
import com.homecare.media.v1.ListStaleReservationsResponse;
import com.homecare.media.v1.MediaInternalServiceGrpc.MediaInternalServiceBlockingStub;
import com.homecare.media.v1.StaleReservationInfo;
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
public class HouseholdMediaAdapter {

    public static final String SERVICE_NAME = "household-service";
    private static final Logger log = LoggerFactory.getLogger(HouseholdMediaAdapter.class);

    private final HouseholdOutboxEventRepository outboxRepository;
    private final ObjectMapper objectMapper;
    private final HomecareSecurityProperties securityProperties;

    @GrpcClient("mediaService")
    private MediaInternalServiceBlockingStub mediaStub;

    private MediaInternalClient overrideClient;

    @Autowired
    public HouseholdMediaAdapter(
            HouseholdOutboxEventRepository outboxRepository,
            ObjectMapper objectMapper,
            HomecareSecurityProperties securityProperties) {
        this.outboxRepository = outboxRepository;
        this.objectMapper = objectMapper;
        this.securityProperties = securityProperties;
    }

    HouseholdMediaAdapter(
            MediaInternalClient mediaClient,
            HouseholdOutboxEventRepository outboxRepository,
            ObjectMapper objectMapper,
            HomecareSecurityProperties securityProperties) {
        this(outboxRepository, objectMapper, securityProperties);
        this.overrideClient = mediaClient;
    }

    public void reserveAndEnqueueWarrantyEvidence(
            ActorContext actor,
            UUID organizationId,
            UUID warrantyId,
            UUID mediaId,
            Instant now) {
        if (mediaId == null) {
            return;
        }
        MediaInternalClient client = currentClientOrNull();
        if (client == null) {
            throw new DomainException(CommonErrorCode.INTERNAL_ERROR, "Media service gRPC client is unavailable.");
        }
        UUID reservationId = UUID.randomUUID();
        try {
            client.reserveMedia(
                    reservationId,
                    List.of(mediaId),
                    actor != null ? actor.userId() : "",
                    organizationId,
                    MediaPurpose.WARRANTY_EVIDENCE.name(),
                    SERVICE_NAME,
                    "WARRANTY",
                    warrantyId.toString());
        } catch (StatusRuntimeException ex) {
            throw translateGrpcError(ex);
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) {
                        try {
                            client.abortReservation(reservationId, List.of(mediaId), "household_tx_rolled_back");
                        } catch (Exception ex) {
                            log.warn("Best-effort abortReservation failed for {}: {}", reservationId, ex.getMessage());
                        }
                    }
                }
            });
        }

        Map<String, Object> envelope = MediaEventPayloads.mediaAttachedEnvelope(
                reservationId,
                reservationId,
                List.of(mediaId),
                SERVICE_NAME,
                "WARRANTY",
                warrantyId.toString(),
                List.of(),
                now);
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize household media.attached.v1 payload", ex);
        }
        outboxRepository.save(HouseholdOutboxEvent.builder()
                .id(reservationId)
                .aggregateType("WARRANTY")
                .aggregateId(warrantyId)
                .eventType(DomainEventContracts.MEDIA_ATTACHED)
                .routingKey(DomainEventContracts.MEDIA_ATTACHED)
                .payloadJson(json)
                .status(EntityStatus.PENDING.name())
                .retryCount(0)
                .nextAttemptAt(now)
                .createdAt(now)
                .build());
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
            log.debug("Skipped household stale-media reconciliation sweep: {}", ex.getMessage());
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
