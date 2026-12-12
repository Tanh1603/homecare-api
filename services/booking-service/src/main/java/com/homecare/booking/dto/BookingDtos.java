package com.homecare.booking.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.NoArgsConstructor;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class BookingDtos {

    @Builder
    public record CreateBookingRequest(
            @JsonAlias({"serviceId", "offeringId"}) @NotNull UUID serviceId,
            UUID deviceId,
            String deviceType,
            @JsonAlias({"preferredStart", "scheduledAt"}) Instant preferredStart,
            Instant preferredEnd,
            String address,
            String notes,
            String bookingType,
            UUID warrantyId,
            UUID preferredProviderId,
            UUID serviceAddressId,
            UUID orderId,
            UUID orderLineId,
            String purpose,
            List<UUID> issueMediaIds,
            @Size(max = 128) String clientRequestId) {
        public CreateBookingRequest(
                UUID serviceId, UUID deviceId, String deviceType, Instant preferredStart, Instant preferredEnd,
                String address, String notes, String bookingType, UUID warrantyId, UUID preferredProviderId,
                UUID serviceAddressId, UUID orderId, UUID orderLineId, String purpose, List<UUID> issueMediaIds) {
            this(serviceId, deviceId, deviceType, preferredStart, preferredEnd, address, notes, bookingType,
                    warrantyId, preferredProviderId, serviceAddressId, orderId, orderLineId, purpose, issueMediaIds, null);
        }
    }

    public record AddressSnapshotResponse(
            UUID addressId,
            String recipientName,
            String phoneNumber,
            String addressLine,
            String wardCode,
            String wardName,
            String provinceCode,
            String provinceName,
            String formattedAddress,
            Double latitude,
            Double longitude) {
    }

    public record CancelBookingRequest(
            String reason) {
    }

    public record AssignRequest(@NotNull UUID technicianId, String reason) {}

    public record OfferDecisionRequest(Long generation, String reason) {}

    public record FreeRescheduleRequest(
            @NotNull Instant preferredStart,
            @NotNull Instant preferredEnd,
            String reason) {
    }

    public record LinkDeviceRequest(@NotNull UUID deviceId) {
    }

    public record RescheduleBookingRequest(
            @NotNull Instant preferredStart,
            @NotNull Instant preferredEnd,
            String reason) {
    }

    public record ConfirmRescheduleRequest(
            boolean approved,
            String reason) {
    }

    public record ReportNoShowRequest(
            @NotBlank String resolutionAction,
            String reason) {
    }

    @Builder
    public record CreateWorkUpdateRequest(
            @JsonAlias({"kind", "status"}) @NotBlank String kind,
            @JsonAlias({"note", "notes"}) String note,
            @PositiveOrZero Long extraCost,
            List<UUID> evidenceIds,
            String partSource,
            UUID partOrderLineId) {
        public CreateWorkUpdateRequest(String kind, String note) {
            this(kind, note, null, List.of(), null, null);
        }
    }

    public record ApproveExtraCostRequest(
            boolean approved,
            String note) {
    }

    public record WorkEvidenceResponse(
            UUID id,
            UUID bookingId,
            String contentType,
            long sizeBytes,
            Instant createdAt,
            String signedUrl) {
    }

    public record BookingHistoryResponse(
            UUID id,
            String fromStatus,
            String toStatus,
            String actorId,
            String actorName,
            String reason,
            Instant occurredAt) {}

    public record WorkUpdateResponse(
            UUID id,
            UUID bookingId,
            String technicianProfileId,
            String kind,
            String note,
            Long extraCost,
            String extraCostStatus,
            String partSource,
            UUID partOrderLineId,
            List<WorkEvidenceResponse> evidence,
            Instant createdAt) {}

    @Builder
    public record BookingResponse(
            UUID id,
            String requesterProfileId,
            String requesterName,
            UUID serviceId,
            String serviceName,
            UUID providerId,
            String bookingType,
            UUID orderId,
            UUID orderLineId,
            String purpose,
            UUID warrantyId,
            UUID deviceId,
            String deviceType,
            UUID assignedTechnicianId,
            String assignedTechnicianProfileId,
            String assignedTechnicianName,
            Instant preferredStart,
            Instant preferredEnd,
            String address,
            String notes,
            String status,
            String allocationStatus,
            String assignmentStatus,
            long assignmentGeneration,
            Instant offerExpiresAt,
            Instant assignmentCommittedAt,
            boolean technicianCommitted,
            boolean freeRescheduleAvailable,
            String reassignmentReason,
            long quotedPrice,
            Long version,
            Instant createdAt,
            Instant updatedAt,
            List<BookingHistoryResponse> history,
            List<WorkUpdateResponse> workUpdates,
            AddressSnapshotResponse addressSnapshot,
            int rescheduleCount,
            Instant pendingRescheduleStart,
            Instant pendingRescheduleEnd,
            String pendingRescheduleBy,
            String pendingRescheduleReason,
            String inspectionFeePolicy,
            String completionSummary,
            List<UUID> issueMediaIds,
            String providerName,
            String serviceCategoryCode,
            String serviceCategoryName) {}

    public record IssueMediaUrlResponse(
            UUID mediaId,
            String url) {
    }

    public record AvailabilityPreviewRequest(
            @JsonAlias({"serviceId", "offeringId"}) @NotNull UUID serviceId,
            UUID serviceAddressId,
            UUID deviceId,
            String deviceType,
            @JsonAlias({"preferredStart", "scheduledAt"}) Instant preferredStart,
            Instant preferredEnd) {
    }

    public record AvailabilityPreviewResponse(
            String status,
            List<String> reasonCodes,
            List<String> messages,
            List<String> missingSpecKeys,
            int estimatedDurationMinutes,
            String priceType,
            long basePrice,
            long inspectionFee,
            String inspectionFeePolicy,
            String compatibilityStatus,
            String compatibilityMode,
            boolean feasibleViaReplan,
            String outcomeStatus,
            int bufferPrepMinutes,
            int bufferTravelMinutes,
            int bufferCleanupMinutes) {
        public AvailabilityPreviewResponse(
                String status, List<String> reasonCodes, List<String> messages, List<String> missingSpecKeys,
                int estimatedDurationMinutes, String priceType, long basePrice, long inspectionFee,
                String inspectionFeePolicy, String compatibilityStatus, String compatibilityMode) {
            this(status, reasonCodes, messages, missingSpecKeys, estimatedDurationMinutes, priceType,
                    basePrice, inspectionFee, inspectionFeePolicy, compatibilityStatus, compatibilityMode,
                    false, "AVAILABLE".equals(status) ? "FEASIBLE" : "INFEASIBLE", 10, 15, 5);
        }
    }

    public record VerifyBookingReviewEligibilityResponse(
            boolean eligible,
            UUID bookingId,
            UUID providerId,
            UUID serviceId,
            String status,
            Instant acceptedAt,
            boolean warrantyRework) {}
}
