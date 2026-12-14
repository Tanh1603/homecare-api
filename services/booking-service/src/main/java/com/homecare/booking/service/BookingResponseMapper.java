package com.homecare.booking.service;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.homecare.booking.dto.BookingDtos.AddressSnapshotResponse;
import com.homecare.booking.dto.BookingDtos.BookingHistoryResponse;
import com.homecare.booking.dto.BookingDtos.BookingResponse;
import com.homecare.booking.dto.BookingDtos.WorkEvidenceResponse;
import com.homecare.booking.dto.BookingDtos.WorkUpdateResponse;
import com.homecare.booking.entity.AssignmentStatus;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.BookingHistoryEntry;
import com.homecare.booking.entity.WorkEvidenceEntity;
import com.homecare.booking.entity.WorkUpdateEntity;
import com.homecare.booking.repository.WorkEvidenceRepository;

import lombok.RequiredArgsConstructor;

/**
 * Maps {@link BookingEntity} and its history, work updates, and signed evidence URLs
 * into {@link BookingResponse} DTOs.
 */
@Component
@RequiredArgsConstructor
public class BookingResponseMapper {

    private final WorkEvidenceRepository workEvidenceRepository;
    private final WorkEvidenceStoragePort workEvidenceStorage;

    public BookingResponse toBookingResponse(
            BookingEntity b,
            List<BookingHistoryEntry> historyEntities,
            List<WorkUpdateEntity> updateEntities,
            boolean includeSignedEvidenceUrls) {
        List<BookingHistoryResponse> history = historyEntities
                .stream()
                .map(h -> new BookingHistoryResponse(
                        h.getId(), h.getFromStatus(), h.getToStatus(), h.getActorId(), h.getActorName(),
                        h.getReason(), h.getOccurredAt()))
                .toList();
        Map<UUID, List<WorkEvidenceResponse>> evidenceByUpdate = Map.of();
        if (includeSignedEvidenceUrls && !updateEntities.isEmpty()) {
            List<UUID> updateIds = updateEntities.stream().map(WorkUpdateEntity::getId).toList();
            evidenceByUpdate = workEvidenceRepository.findByWorkUpdateIdIn(updateIds).stream()
                    .collect(Collectors.groupingBy(
                            WorkEvidenceEntity::getWorkUpdateId,
                            Collectors.mapping(
                                    ev -> new WorkEvidenceResponse(
                                            ev.getId(),
                                            ev.getBookingId(),
                                            ev.getContentType(),
                                            ev.getSizeBytes(),
                                            ev.getCreatedAt(),
                                            ev.getMediaId() != null
                                                    ? workEvidenceStorage.createSignedUrlForMedia(
                                                            ev.getMediaId(), ev.getBucket(), ev.getObjectKey(), 300)
                                                    : workEvidenceStorage.createSignedUrl(ev.getBucket(), ev.getObjectKey(), 300)),
                                    Collectors.toList())));
        }
        Map<UUID, List<WorkEvidenceResponse>> finalEvidenceByUpdate = evidenceByUpdate;
        List<WorkUpdateResponse> updates = updateEntities
                .stream()
                .map(u -> new WorkUpdateResponse(
                        u.getId(),
                        u.getBookingId(),
                        u.getTechnicianProfileId(),
                        u.getKind(),
                        u.getNote(),
                        u.getExtraCost(),
                        u.getExtraCostStatus() != null ? u.getExtraCostStatus() : "NONE",
                        u.getPartSource(),
                        u.getPartOrderLineId(),
                        finalEvidenceByUpdate.getOrDefault(u.getId(), List.of()),
                        u.getCreatedAt()))
                .toList();
        return BookingResponse.builder()
                .id(b.getId())
                .requesterProfileId(b.getRequesterProfileId())
                .requesterName(b.getRequesterName())
                .serviceId(b.getServiceId())
                .serviceName(b.getServiceName())
                .providerId(b.getProviderId())
                .bookingType(b.getBookingType())
                .orderId(b.getOrderId())
                .orderLineId(b.getOrderLineId())
                .purpose(b.getPurpose())
                .warrantyId(b.getWarrantyId())
                .deviceId(b.getDeviceId())
                .deviceType(b.getDeviceType())
                .assignedTechnicianId(b.getAssignedTechnicianId())
                .assignedTechnicianProfileId(b.getAssignedTechnicianProfileId())
                .assignedTechnicianName(b.getAssignedTechnicianName())
                .preferredStart(b.getPreferredStart())
                .preferredEnd(b.getPreferredEnd())
                .address(b.getAddress())
                .notes(b.getNotes())
                .status(b.getStatus())
                .allocationStatus(b.getAllocationStatus())
                .assignmentStatus(b.getAssignmentStatus())
                .assignmentGeneration(b.getAssignmentGeneration())
                .offerExpiresAt(b.getOfferExpiresAt())
                .assignmentCommittedAt(b.getAssignmentCommittedAt())
                .technicianCommitted(AssignmentStatus.COMMITTED.name().equalsIgnoreCase(b.getAssignmentStatus()))
                .freeRescheduleAvailable(AssignmentStatus.UNFULFILLABLE.name().equalsIgnoreCase(b.getAssignmentStatus())
                        && Set.of("REQUESTED", "ASSIGNED").contains(b.getStatus()))
                .reassignmentReason(b.getReassignmentReason())
                .quotedPrice(b.getQuotedPrice())
                .version(b.getVersion())
                .createdAt(b.getCreatedAt())
                .updatedAt(b.getUpdatedAt())
                .history(history)
                .workUpdates(updates)
                .addressSnapshot(b.getServiceAddressId() == null ? null : new AddressSnapshotResponse(
                        b.getServiceAddressId(),
                        b.getRecipientName(),
                        b.getPhoneNumber(),
                        b.getAddressLine(),
                        b.getWardCode(),
                        b.getWardName(),
                        b.getProvinceCode(),
                        b.getProvinceName(),
                        b.getFormattedAddress(),
                        b.getLatitude(),
                        b.getLongitude()))
                .rescheduleCount(b.getRescheduleCount())
                .pendingRescheduleStart(b.getPendingRescheduleStart())
                .pendingRescheduleEnd(b.getPendingRescheduleEnd())
                .pendingRescheduleBy(b.getPendingRescheduleBy())
                .pendingRescheduleReason(b.getPendingRescheduleReason())
                .inspectionFeePolicy(b.getInspectionFeePolicy())
                .completionSummary(b.getCompletionSummary())
                .issueMediaIds(b.getIssueMediaIds() != null ? List.copyOf(b.getIssueMediaIds()) : List.of())
                .providerName(b.getProviderName())
                .serviceCategoryCode(b.getServiceCategoryCode())
                .serviceCategoryName(b.getServiceCategoryName())
                .build();
    }
}
