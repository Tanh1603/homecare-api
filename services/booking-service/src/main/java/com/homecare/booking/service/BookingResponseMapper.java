package com.homecare.booking.service;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.homecare.booking.dto.BookingDtos.AddressSnapshotResponse;
import com.homecare.booking.dto.BookingDtos.BookingHistoryResponse;
import com.homecare.booking.dto.BookingDtos.BookingResponse;
import com.homecare.booking.dto.BookingDtos.WorkEvidenceResponse;
import com.homecare.booking.dto.BookingDtos.WorkUpdateResponse;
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
        return new BookingResponse(
                b.getId(),
                b.getRequesterProfileId(),
                b.getRequesterName(),
                b.getServiceId(),
                b.getServiceName(),
                b.getProviderId(),
                b.getBookingType(),
                b.getOrderId(),
                b.getOrderLineId(),
                b.getPurpose(),
                b.getWarrantyId(),
                b.getDeviceId(),
                b.getDeviceType(),
                b.getAssignedTechnicianId(),
                b.getAssignedTechnicianProfileId(),
                b.getAssignedTechnicianName(),
                b.getPreferredStart(),
                b.getPreferredEnd(),
                b.getAddress(),
                b.getNotes(),
                b.getStatus(),
                b.getAllocationStatus(),
                b.getQuotedPrice(),
                b.getVersion(),
                b.getCreatedAt(),
                b.getUpdatedAt(),
                history,
                updates,
                b.getServiceAddressId() == null ? null : new AddressSnapshotResponse(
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
                        b.getLongitude()),
                b.getRescheduleCount(),
                b.getPendingRescheduleStart(),
                b.getPendingRescheduleEnd(),
                b.getPendingRescheduleBy(),
                b.getPendingRescheduleReason(),
                b.getInspectionFeePolicy(),
                b.getCompletionSummary(),
                b.getIssueMediaIds() != null ? List.copyOf(b.getIssueMediaIds()) : List.of(),
                b.getProviderName(),
                b.getServiceCategoryCode(),
                b.getServiceCategoryName());
    }
}
