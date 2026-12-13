package com.homecare.booking.service;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Comparator;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.homecare.booking.client.CommerceGrpcClientAdapter;
import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.HouseholdVerificationClient.VerifiedDeviceDetails;
import com.homecare.booking.client.HouseholdVerificationClient.WarrantyVerificationResult;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.commerce.v1.ClaimInstallationEntitlementResponse;
import com.homecare.commerce.v1.MarkInstallationLifecycleResponse;
import com.homecare.booking.config.BookingAssignmentPolicyProperties;
import com.homecare.booking.dto.BookingDtos.ApproveExtraCostRequest;
import com.homecare.booking.dto.BookingDtos.BookingResponse;
import com.homecare.booking.dto.BookingDtos.CancelBookingRequest;
import com.homecare.booking.dto.BookingDtos.ConfirmRescheduleRequest;
import com.homecare.booking.dto.BookingDtos.CreateBookingRequest;
import com.homecare.booking.dto.BookingDtos.CreateWorkUpdateRequest;
import com.homecare.booking.dto.BookingDtos.FreeRescheduleRequest;
import com.homecare.booking.dto.BookingDtos.IssueMediaUrlResponse;
import com.homecare.booking.dto.BookingDtos.OfferDecisionRequest;
import com.homecare.booking.dto.BookingDtos.ReportNoShowRequest;
import com.homecare.booking.dto.BookingDtos.RescheduleBookingRequest;
import com.homecare.booking.dto.BookingDtos.VerifyBookingReviewEligibilityResponse;
import com.homecare.booking.entity.AssignmentAttemptEntity;
import com.homecare.booking.entity.AssignmentStatus;
import com.homecare.booking.entity.BookingAllocationSagaEntity;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.BookingStatus;
import com.homecare.booking.entity.BookingHistoryEntry;
import com.homecare.booking.entity.BookingOutboxEventEntity;
import com.homecare.booking.entity.BookingPurpose;
import com.homecare.booking.entity.WorkEvidenceEntity;
import com.homecare.booking.entity.WorkUpdateEntity;
import com.homecare.booking.exception.BookingErrorCode;
import com.homecare.booking.repository.AssignmentAttemptRepository;
import com.homecare.booking.repository.BookingAllocationSagaRepository;
import com.homecare.booking.repository.BookingHistoryRepository;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.booking.repository.QuotationRepository;
import com.homecare.booking.repository.WorkEvidenceRepository;
import com.homecare.booking.repository.WorkUpdateRepository;
import com.homecare.booking.security.BookingAccessPolicy;
import com.homecare.booking.security.BookingReadScope;
import com.homecare.booking.security.BookingSpecifications;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.common.web.EtagSupport;
import com.homecare.common.web.PageResponse;
import com.homecare.provider.v1.BookingTechnicianAvailabilityRequest;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.provider.v1.VerifyOfferingResponse;
import com.homecare.provider.v1.SwappedAllocation;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class BookingLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(BookingLifecycleService.class);
    public static final String EXCHANGE = DomainEventContracts.EXCHANGE;

    public static final int MAX_RESCHEDULES_PER_BOOKING = 2;

    private final BookingRepository bookingRepository;
    private final BookingHistoryRepository historyRepository;
    private final WorkUpdateRepository workUpdateRepository;
    private final WorkEvidenceRepository workEvidenceRepository;
    private final WorkEvidenceStoragePort workEvidenceStorage;
    private final BookingResponseMapper responseMapper;
    private final BookingAllocationSagaRepository sagaRepository;
    private final AssignmentAttemptRepository attemptRepository;
    private final BookingOutboxEventRepository outboxEventRepository;
    private final QuotationRepository quotationRepository;
    private final QuotationService quotationService;
    private final ServiceRequestService serviceRequestService;
    private final ProviderGrpcClientAdapter providerGrpcClient;
    private final HouseholdVerificationClient householdVerificationClient;
    private final BookingAccessPolicy accessPolicy;
    private final ObjectProvider<WarrantySnapshotService> warrantySnapshotServiceProvider;
    private final ObjectProvider<CommerceGrpcClientAdapter> commerceGrpcClientProvider;
    private final BookingAssignmentPolicyProperties assignmentPolicy;
    private final PlatformTransactionManager transactionManager;
    private final ObjectMapper objectMapper;

    // Never add @Transactional here: DB locks and connections must NOT be held across gRPC calls.
    public BookingResponse createBooking(String requesterProfileId, CreateBookingRequest request) {
        return createBooking(requesterProfileId, null, request);
    }

    public BookingResponse createBooking(String requesterProfileId, String requesterName, CreateBookingRequest request) {
        String fingerprint = bookingRequestFingerprint(request);
        String normalizedClientRequestId = request.clientRequestId() != null && !request.clientRequestId().isBlank()
                ? request.clientRequestId().trim()
                : null;
        if (normalizedClientRequestId != null && normalizedClientRequestId.length() > 128) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "clientRequestId must be at most 128 characters.");
        }
        if (normalizedClientRequestId != null) {
            var existingByClientId = bookingRepository
                    .findByRequesterProfileIdAndClientRequestId(requesterProfileId, normalizedClientRequestId);
            if (existingByClientId.isPresent()) {
                verifyRequestFingerprint(existingByClientId.get(), fingerprint);
                return toBookingResponse(existingByClientId.get());
            }
        }

        boolean isWarrantyClaim = request.warrantyId() != null
                || "WARRANTY_CLAIM".equalsIgnoreCase(request.bookingType());
        String normalizedPurpose = request.purpose() == null || request.purpose().isBlank()
                ? BookingPurpose.REPAIR.name()
                : request.purpose().trim().toUpperCase();
        boolean isInstallationBooking = BookingPurpose.INSTALLATION.name().equals(normalizedPurpose);
        if (isInstallationBooking) {
            if (isWarrantyClaim) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Warranty claim bookings cannot use purpose INSTALLATION.");
            }
            if (request.orderLineId() == null) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "orderLineId is required for INSTALLATION bookings.");
            }
        }
        if (!isWarrantyClaim && request.serviceAddressId() == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "serviceAddressId is required for marketplace bookings.");
        }
        if (request.serviceAddressId() == null && (request.address() == null || request.address().isBlank())) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Either serviceAddressId or address is required.");
        }
        HouseholdVerificationClient.ResolvedServiceAddress resolvedAddress = request.serviceAddressId() != null
                ? householdVerificationClient.resolveUserAddress(request.serviceAddressId(), requesterProfileId)
                : null;
        if (request.serviceAddressId() != null && resolvedAddress == null) {
            throw new DomainException(BookingErrorCode.HOUSEHOLD_SERVICE_UNAVAILABLE,
                    "Unable to verify selected service address.");
        }
        if (!isWarrantyClaim && (resolvedAddress == null || resolvedAddress.provinceCode() == null
                || resolvedAddress.provinceCode().isBlank()
                || resolvedAddress.wardCode() == null || resolvedAddress.wardCode().isBlank())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "The selected service address is missing verified province or ward codes.");
        }
        String canonicalAddress = resolvedAddress != null
                ? resolvedAddress.formattedAddress()
                : request.address().trim();

        Instant now = Instant.now();
        Instant preferredStart = request.preferredStart() != null
                ? request.preferredStart()
                : now.plus(2, ChronoUnit.HOURS);
        if (isWarrantyClaim && request.preferredEnd() != null && !request.preferredEnd().isAfter(preferredStart)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "preferredEnd must be after preferredStart.");
        }

        String bookingType = isWarrantyClaim ? "WARRANTY_CLAIM" : "STANDARD";

        UUID resolvedDeviceId = request.deviceId();
        String resolvedDeviceType;
        UUID warrantyOrganizationId = null;

        VerifiedDeviceDetails verifiedDevice = null;
        if (isWarrantyClaim) {
            WarrantyVerificationResult warrantyResult = householdVerificationClient.verifyWarranty(
                    request.warrantyId(), requesterProfileId);
            if (resolvedDeviceId == null) {
                resolvedDeviceId = warrantyResult.deviceId();
            }
            resolvedDeviceType = warrantyResult.deviceType() != null && !warrantyResult.deviceType().isBlank()
                    ? warrantyResult.deviceType()
                    : request.deviceType();
            warrantyOrganizationId = warrantyResult.organizationId();
        } else {
            verifiedDevice = householdVerificationClient.verifyDeviceDetails(
                    request.deviceId(), requesterProfileId);
            resolvedDeviceType = verifiedDevice != null
                    && verifiedDevice.deviceType() != null
                    && !verifiedDevice.deviceType().isBlank()
                    ? verifiedDevice.deviceType()
                    : request.deviceType();
        }

        UUID bookingId = UUID.randomUUID();
        String intentId = "alloc-" + bookingId;

        VerifyOfferingResponse offering;
        try {
            offering = !isWarrantyClaim && resolvedAddress != null
                    ? providerGrpcClient.verifyOffering(
                            request.serviceId(), resolvedAddress.provinceCode(), resolvedAddress.wardCode())
                    : providerGrpcClient.verifyOffering(request.serviceId());
        } catch (Exception e) {
            log.warn("gRPC VerifyOffering failed for service {}: {}", request.serviceId(), e.getMessage());
            throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE);
        }

        boolean available = offering != null && (offering.getActive()
                || (isWarrantyClaim && offering.getCategoryInactive() && offering.getWarrantyEligible()));
        if (!available) {
            throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE);
        }
        if (!isWarrantyClaim && !offering.getCoverageChecked()) {
            throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE,
                    "Unable to verify offering coverage for the selected address.");
        }
        if (!isWarrantyClaim && !offering.getCoverageMatched()) {
            throw new DomainException(HttpStatus.CONFLICT, "OUTSIDE_COVERAGE",
                    "Địa chỉ đã chọn nằm ngoài khu vực phục vụ của dịch vụ này.");
        }
        if (!isWarrantyClaim && "QUOTE_REQUIRED".equals(offering.getPriceType())) {
            throw new DomainException(HttpStatus.CONFLICT, "QUOTATION_REQUIRED",
                    "Dịch vụ này cần được báo giá. Vui lòng gửi yêu cầu dịch vụ.");
        }
        DeviceCompatibilityEnforcer.enforce(
                providerGrpcClient,
                offering.getCompatibilityMode(),
                request.serviceId(),
                verifiedDevice,
                isWarrantyClaim,
                false);

        int durationMins = offering.getEstimatedDurationMinutes() > 0
                ? offering.getEstimatedDurationMinutes()
                : 60;
        Instant preferredEnd = isWarrantyClaim && request.preferredEnd() != null
                ? request.preferredEnd()
                : preferredStart.plus(durationMins, ChronoUnit.MINUTES);
        if (!preferredEnd.isAfter(preferredStart)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "preferredEnd must be after preferredStart.");
        }
        String finalDeviceType = (resolvedDeviceType != null && !resolvedDeviceType.isBlank())
                ? resolvedDeviceType
                : offering.getCategory();

        UUID offeringProviderId = parseUuidOrNull(offering.getProviderId());
        UUID targetProviderId;
        boolean strictProviderMatch;
        long quotedPrice;

        if (isWarrantyClaim) {
            // Flow 1: In-Warranty Claim -> Free (0 VND) and strictly locked to the selling
            // store (organizationId)
            targetProviderId = warrantyOrganizationId != null ? warrantyOrganizationId : offeringProviderId;
            strictProviderMatch = true;
            quotedPrice = 0L;
        } else {
            // A Marketplace booking is bound to the provider whose offering was verified.
            // Cross-provider technician fallback would bypass that provider's coverage and pricing.
            if (offeringProviderId == null) {
                throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE,
                        "Selected service offering has no valid provider.");
            }
            if (request.preferredProviderId() != null && !request.preferredProviderId().equals(offeringProviderId)) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "preferredProviderId must own the selected service offering.");
            }
            targetProviderId = offeringProviderId;
            strictProviderMatch = true;
            quotedPrice = offering.getBasePrice();
        }

        UUID effectiveOrderId = request.orderId();
        UUID effectiveDeviceId = resolvedDeviceId;
        if (isInstallationBooking) {
            CommerceGrpcClientAdapter commerceClient = commerceGrpcClientProvider != null
                    ? commerceGrpcClientProvider.getIfAvailable()
                    : null;
            if (commerceClient == null) {
                throw new DomainException(CommonErrorCode.INTERNAL_ERROR,
                        "Commerce verification client unavailable.");
            }
            ClaimInstallationEntitlementResponse claim;
            try {
                claim = commerceClient.claimInstallationEntitlement(
                        request.orderLineId(),
                        requesterProfileId,
                        bookingId,
                        targetProviderId,
                        request.serviceId());
            } catch (Exception ex) {
                log.warn("gRPC ClaimInstallationEntitlement failed for line {}: {}",
                        request.orderLineId(), ex.getMessage());
                throw new DomainException(CommonErrorCode.CONFLICT,
                        "Unable to claim installation entitlement for orderLineId.");
            }
            if (!claim.getClaimed()) {
                throw new DomainException(CommonErrorCode.CONFLICT,
                        claim.getReason().isBlank()
                                ? "Installation entitlement cannot be claimed."
                                : claim.getReason());
            }
            UUID claimedOrderId = parseUuidOrNull(claim.getOrderId());
            if (request.orderId() != null && claimedOrderId != null && !request.orderId().equals(claimedOrderId)) {
                safeReleaseInstallationEntitlement(request.orderLineId(), bookingId, "ORDER_ID_MISMATCH");
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "orderId does not match orderLineId entitlement.");
            }
            if (claimedOrderId != null) {
                effectiveOrderId = claimedOrderId;
            }
            if (effectiveDeviceId == null) {
                effectiveDeviceId = parseUuidOrNull(claim.getTargetDeviceId());
            }
            quotedPrice = claim.getInstallAmount();
        }

        UUID providerId = targetProviderId;
        UUID operationId = UUID.randomUUID();
        UUID claimToken = UUID.randomUUID();
        UUID finalOrderId = effectiveOrderId;
        UUID finalDeviceId = effectiveDeviceId;
        long finalQuotedPrice = quotedPrice;
        List<UUID> issueMediaIds = normalizeIssueMediaIds(request.issueMediaIds());
        String serviceName = offering.getName().isBlank() ? "Dịch vụ HomeCare" : offering.getName();
        String serviceAreaCode = joinAreaCodes(
                resolvedAddress != null ? resolvedAddress.provinceCode() : null,
                resolvedAddress != null ? resolvedAddress.wardCode() : null);
        Instant initialOfferExpiresAt = computeOfferExpiry(preferredStart, now);

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        try {
            tx.executeWithoutResult(txStatus -> {
                sagaRepository.save(BookingAllocationSagaEntity.builder()
                        .id(UUID.randomUUID())
                        .bookingId(bookingId)
                        .intentId(intentId)
                        .sagaStatus("OFFERING_VERIFIED")
                        .currentStep("ALLOCATE_TECHNICIAN")
                        .providerId(providerId)
                        .retryCount(0)
                        .startedAt(now)
                        .updatedAt(now)
                        .build());

                bookingRepository.saveAndFlush(BookingEntity.builder()
                        .id(bookingId)
                        .requesterProfileId(requesterProfileId)
                        .requesterName(requesterName)
                        .serviceId(request.serviceId())
                        .serviceName(serviceName)
                        .providerName(offering.getProviderName())
                        .serviceCategoryCode(offering.getCategory())
                        .serviceCategoryName(offering.getCategoryName())
                        .providerId(providerId)
                        .preferredProviderId(request.preferredProviderId())
                        .bookingType(bookingType)
                        .orderId(finalOrderId)
                        .orderLineId(request.orderLineId())
                        .purpose(normalizedPurpose)
                        .productReady(isInstallationBooking)
                        .warrantyId(request.warrantyId())
                        .deviceId(finalDeviceId)
                        .deviceType(finalDeviceType)
                        .issueMediaIds(new ArrayList<>(issueMediaIds))
                        .preferredStart(preferredStart)
                        .preferredEnd(preferredEnd)
                        .address(canonicalAddress)
                        .serviceAddressId(resolvedAddress != null ? resolvedAddress.addressId() : null)
                        .recipientName(resolvedAddress != null ? resolvedAddress.recipientName() : null)
                        .phoneNumber(resolvedAddress != null ? resolvedAddress.phoneNumber() : null)
                        .addressLine(resolvedAddress != null ? resolvedAddress.addressLine() : null)
                        .wardCode(resolvedAddress != null ? resolvedAddress.wardCode() : null)
                        .wardName(resolvedAddress != null ? resolvedAddress.wardName() : null)
                        .provinceCode(resolvedAddress != null ? resolvedAddress.provinceCode() : null)
                        .provinceName(resolvedAddress != null ? resolvedAddress.provinceName() : null)
                        .formattedAddress(resolvedAddress != null ? resolvedAddress.formattedAddress() : null)
                        .latitude(resolvedAddress != null ? resolvedAddress.latitude() : null)
                        .longitude(resolvedAddress != null ? resolvedAddress.longitude() : null)
                        .notes(request.notes())
                        .status("REQUESTED")
                        .allocationStatus("ALLOCATING")
                        .assignmentStatus(AssignmentStatus.UNASSIGNED.name())
                        .assignmentGeneration(0L)
                        .clientRequestId(normalizedClientRequestId)
                        .clientRequestFingerprint(fingerprint)
                        .quotedPrice(finalQuotedPrice)
                        .createdAt(now)
                        .updatedAt(now)
                        .build());

            attemptRepository.saveAndFlush(AssignmentAttemptEntity.builder()
                    .operationId(operationId)
                    .bookingId(bookingId)
                    .serviceId(request.serviceId())
                    .deviceType(finalDeviceType)
                    .preferredStart(preferredStart)
                    .preferredEnd(preferredEnd)
                    .providerId(targetProviderId)
                    .strictProviderMatch(strictProviderMatch)
                    .technicianId(null)
                    .status("ALLOCATING")
                    .claimToken(claimToken)
                    .leaseUntil(now.plusSeconds(15))
                    .retryCount(0)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());

            recordHistory(bookingId, null, "REQUESTED", requesterProfileId, "Booking requested (" + bookingType + ")");
            });
        } catch (DataIntegrityViolationException dupEx) {
            if (isInstallationBooking) {
                safeReleaseInstallationEntitlement(request.orderLineId(), bookingId, "BOOKING_TX_CONFLICT");
            }
            if (normalizedClientRequestId != null) {
                var existing = bookingRepository.findByRequesterProfileIdAndClientRequestId(
                        requesterProfileId, normalizedClientRequestId);
                if (existing.isPresent()) {
                    verifyRequestFingerprint(existing.get(), fingerprint);
                    return toBookingResponse(existing.get());
                }
            }
            throw dupEx;
        } catch (RuntimeException ex) {
            if (isInstallationBooking) {
                safeReleaseInstallationEntitlement(request.orderLineId(), bookingId, "BOOKING_TX_FAILED");
            }
            throw ex;
        }

        AllocateTechnicianResponse alloc = null;
        Exception allocError = null;
        try {
            ProviderGrpcClientAdapter.setAllocationHints(serviceAreaCode, initialOfferExpiresAt);
            alloc = providerGrpcClient.allocateTechnician(
                    operationId,
                    intentId,
                    bookingId,
                    request.serviceId(),
                    finalDeviceType,
                    preferredStart,
                    preferredEnd,
                    targetProviderId,
                    strictProviderMatch);
        } catch (Exception e) {
            log.warn("gRPC AllocateTechnician ambiguous/timeout for booking {}: {}", bookingId, e.getMessage());
            allocError = e;
        } finally {
            ProviderGrpcClientAdapter.clearAllocationHints();
        }

        final AllocateTechnicianResponse finalAlloc = alloc;
        final Exception finalAllocError = allocError;
        BookingResponse result;
        try {
            result = tx.execute(txStatus -> {
                Instant finishTime = Instant.now();
                BookingEntity booking = bookingRepository.lockById(bookingId)
                        .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
                BookingAllocationSagaEntity saga = sagaRepository.findByBookingId(bookingId).orElseThrow();
                if (!"REQUESTED".equals(booking.getStatus()) || !"ALLOCATING".equals(booking.getAllocationStatus())) {
                    attemptRepository.transitionKeepingLease(operationId, claimToken, "ALLOCATING", "COMPENSATION_PENDING",
                            finishTime.plusSeconds(5), "BOOKING_CHANGED_DURING_ALLOCATION", finishTime);
                    return toBookingResponse(booking);
                }

                if (finalAllocError != null) {
                    int fenced = attemptRepository.scheduleRetryWithFence(
                            operationId, claimToken, "ALLOCATING", "RECONCILIATION_PENDING",
                            finishTime.plusSeconds(5), finalAllocError.getMessage(), finishTime);
                    if (fenced == 1) {
                        booking.setAllocationStatus("RECONCILIATION_PENDING");
                        booking.setAssignmentStatus(AssignmentStatus.UNASSIGNED.name());
                        booking.setUpdatedAt(finishTime);
                        booking = bookingRepository.saveAndFlush(booking);
                    }
                    persistBookingEvidenceAndWarranty(
                            bookingId, requesterProfileId, providerId, issueMediaIds,
                            isWarrantyClaim, offering, finalDeviceType, finishTime);
                    saga.setSagaStatus("RECONCILIATION_PENDING");
                    saga.setCurrentStep("RECONCILE_ALLOCATION");
                    saga.setFailureReason(finalAllocError.getClass().getSimpleName());
                    saga.setCompensationReason("Ambiguous gRPC timeout/error; queued for reconciliation");
                    saga.setUpdatedAt(finishTime);
                    sagaRepository.save(saga);
                    publishDomainEvent(DomainEventContracts.BOOKING_REQUESTED, booking);
                    return toBookingResponse(booking);
                }

                UUID allocatedProviderId = finalAlloc == null
                        ? null
                        : parseUuidOrNull(finalAlloc.getProviderId());
                boolean providerScopeMatches = !strictProviderMatch
                        || (targetProviderId != null && targetProviderId.equals(allocatedProviderId));
                if (finalAlloc != null && finalAlloc.getAllocated() && !providerScopeMatches) {
                    throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE,
                            "Provider allocation did not match the verified offering provider.");
                }
                if (finalAlloc != null && finalAlloc.getAllocated()) {
                    int fenced = attemptRepository.transitionWithFence(
                            operationId, claimToken, "ALLOCATING", "ALLOCATED", null, finishTime);
                    if (fenced == 0) {
                        throw new DomainException(CommonErrorCode.CONFLICT);
                    }
                    UUID assignedTechId = parseUuidOrNull(finalAlloc.getTechnicianId());
                    UUID actualProviderId = allocatedProviderId;
                    String resolvedAssignStatus = !finalAlloc.getAssignmentStatus().isBlank()
                            ? finalAlloc.getAssignmentStatus()
                            : AssignmentStatus.OFFERED.name();
                    long resolvedGen = finalAlloc.getAssignmentGeneration() > 0
                            ? finalAlloc.getAssignmentGeneration()
                            : 1L;
                    Instant resolvedOfferExpiry = parseOptionalInstant(finalAlloc.getOfferExpiresAtIso(),
                            AssignmentStatus.OFFERED.name().equals(resolvedAssignStatus) ? initialOfferExpiresAt : null);

                    booking.setStatus("ASSIGNED");
                    booking.setAllocationStatus("ALLOCATED");
                    booking.setAssignmentStatus(resolvedAssignStatus);
                    booking.setAssignmentGeneration(resolvedGen);
                    booking.setOfferExpiresAt(resolvedOfferExpiry);
                    booking.setAssignmentCommittedAt(
                            AssignmentStatus.COMMITTED.name().equals(resolvedAssignStatus) ? finishTime : null);
                    booking.setActiveAllocationOperationId(operationId);
                    booking.setProviderId(actualProviderId);
                    booking.setAssignedTechnicianId(assignedTechId);
                    booking.setAssignedTechnicianProfileId(finalAlloc.getTechnicianProfileId());
                    booking.setAssignedTechnicianName(finalAlloc.getTechnicianName());
                    booking.setUpdatedAt(finishTime);
                    booking = bookingRepository.saveAndFlush(booking);

                    persistBookingEvidenceAndWarranty(
                            bookingId, requesterProfileId, providerId, issueMediaIds,
                            isWarrantyClaim, offering, finalDeviceType, finishTime);

                    applySwappedAllocationsLocked(finalAlloc.getSwappedAllocationsList(), finishTime);

                    saga.setSagaStatus("ALLOCATED");
                    saga.setCurrentStep("COMPLETED");
                    saga.setProviderId(actualProviderId);
                    saga.setAssignedTechnicianId(assignedTechId);
                    saga.setUpdatedAt(finishTime);
                    saga.setCompletedAt(finishTime);
                    sagaRepository.save(saga);

                    recordHistory(bookingId, "REQUESTED", "ASSIGNED", "AI_DISPATCHER",
                            "AI Auto-Dispatch offered job to technician " + finalAlloc.getTechnicianName());
                    publishDomainEvent(DomainEventContracts.BOOKING_ASSIGNED, booking);
                    if (AssignmentStatus.OFFERED.name().equals(resolvedAssignStatus)) {
                        publishDomainEvent(DomainEventContracts.BOOKING_OFFERED, booking);
                    }
                    return toBookingResponse(booking);
                }

                String reason = finalAlloc != null ? finalAlloc.getFailureReason() : "NO_AVAILABLE_TECHNICIAN";
                // For marketplace STANDARD bookings, reject immediately instead of leaving orphan UNALLOCATED bookings.
                // Return null so the REQUIRES_NEW transaction commits the cleanup before throwing outside tx.execute.
                if (!isWarrantyClaim && !isInstallationBooking) {
                    cleanupRejectedDraftBooking(booking, saga);
                    return null;
                }

                int fenced = attemptRepository.transitionWithFence(
                        operationId, claimToken, "ALLOCATING", "FAILED", reason, finishTime);
                if (fenced == 1) {
                    booking.setAllocationStatus("UNALLOCATED");
                    booking.setAssignmentStatus(AssignmentStatus.UNASSIGNED.name());
                    booking.setUpdatedAt(finishTime);
                    booking = bookingRepository.saveAndFlush(booking);
                }
                persistBookingEvidenceAndWarranty(
                        bookingId, requesterProfileId, providerId, issueMediaIds,
                        isWarrantyClaim, offering, finalDeviceType, finishTime);
                saga.setCurrentStep("COMPENSATE_TO_REQUESTED");
                saga.setFailureReason(reason);
                saga.setCompensationReason("No technician available; booking kept REQUESTED / UNALLOCATED");
                saga.setSagaStatus("FAILED");
                saga.setUpdatedAt(finishTime);
                saga.setCompletedAt(finishTime);
                sagaRepository.save(saga);
                publishDomainEvent(DomainEventContracts.BOOKING_REQUESTED, booking);
                return toBookingResponse(booking);
            });
        } catch (RuntimeException ex) {
            if (finalAlloc != null && finalAlloc.getAllocated()) {
                compensateAllocation(tx, bookingId, operationId, claimToken, "ALLOCATING", ex.getMessage());
            }
            if (isInstallationBooking) {
                safeReleaseInstallationEntitlement(request.orderLineId(), bookingId, "BOOKING_CONFIRM_FAILED");
            }
            throw ex;
        }
        if (result == null) {
            String outcomeStatus = finalAlloc != null ? finalAlloc.getOutcomeStatus() : "";
            String reason = finalAlloc != null ? finalAlloc.getFailureReason() : "NO_AVAILABLE_TECHNICIAN";
            boolean isUnknownOutcome = "UNKNOWN".equalsIgnoreCase(outcomeStatus)
                    || "ALLOCATION_SOLVER_TIMEOUT".equalsIgnoreCase(reason);
            throw new DomainException(isUnknownOutcome
                    ? BookingErrorCode.ALLOCATION_UNKNOWN
                    : BookingErrorCode.NO_AVAILABLE_TECHNICIAN);
        }
        return result;
    }

    private String bookingRequestFingerprint(CreateBookingRequest request) {
        try {
            String normalizedAddress = request.address() == null || request.address().isBlank()
                    ? null
                    : request.address().trim();
            String normalizedPurpose = request.purpose() == null || request.purpose().isBlank()
                    ? BookingPurpose.REPAIR.name()
                    : request.purpose().trim().toUpperCase(Locale.ROOT);
            byte[] canonical = objectMapper.writeValueAsBytes(Arrays.asList(
                    request.serviceId(), request.deviceId(), request.deviceType(), request.preferredStart(), request.preferredEnd(),
                    normalizedAddress, request.notes(), request.bookingType(), request.warrantyId(), request.preferredProviderId(),
                    request.serviceAddressId(), request.orderId(), request.orderLineId(), normalizedPurpose,
                    normalizeIssueMediaIds(request.issueMediaIds())));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static void verifyRequestFingerprint(BookingEntity booking, String fingerprint) {
        if (!fingerprint.equals(booking.getClientRequestFingerprint())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "clientRequestId đã được dùng cho nội dung khác hoặc không có dấu vết yêu cầu gốc.");
        }
    }

    @Transactional(readOnly = true)
    public PageResponse<BookingResponse> listBookingsPage(
            ActorContext actor, int page, int size, String status, String scope) {
        return listBookingsPage(actor, page, size, status, scope, null, null);
    }

    @Transactional(readOnly = true)
    public PageResponse<BookingResponse> listBookingsPage(
            ActorContext actor, int page, int size, String status, String scope, String purpose, Boolean historical) {
        PageResponse.validate(page, size);
        if (status != null) {
            try {
                BookingStatus.valueOf(status);
            } catch (IllegalArgumentException ex) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
            }
        }
        if (purpose != null) {
            try {
                BookingPurpose.valueOf(purpose);
            } catch (IllegalArgumentException ex) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
            }
        }
        BookingReadScope readScope = accessPolicy.readScope(actor, scope);
        Pageable pageable = PageRequest.of(page - 1, size, Sort.by("createdAt").descending().and(Sort.by("id")));
        var result = bookingRepository.findAll(BookingSpecifications.withScope(readScope, status, purpose, historical), pageable);
        List<BookingEntity> content = result.getContent();
        if (content.isEmpty()) {
            return PageResponse.of(List.of(), page, size, result.getTotalElements());
        }
        List<UUID> ids = content.stream().map(BookingEntity::getId).toList();
        var historyByBooking = historyRepository.findByBookingIdInOrderByOccurredAtAsc(ids).stream()
                .collect(Collectors.groupingBy(BookingHistoryEntry::getBookingId));
        var updatesByBooking = workUpdateRepository.findByBookingIdInOrderByCreatedAtAsc(ids).stream()
                .collect(Collectors.groupingBy(WorkUpdateEntity::getBookingId));
        var items = content.stream()
                .map(b -> toBookingResponse(b,
                        historyByBooking.getOrDefault(b.getId(), List.of()),
                        updatesByBooking.getOrDefault(b.getId(), List.of())))
                .toList();
        return PageResponse.of(items, page, size, result.getTotalElements());
    }

    public record AssignmentCandidate(String technicianId, String fullName, List<String> specialties,
                                      String unavailableReason) {}

    @Transactional(readOnly = true)
    public List<AssignmentCandidate> listAssignmentCandidates(ActorContext actor, UUID bookingId) {
        var booking = requireBooking(bookingId);
        accessPolicy.assertCanAssign(actor, booking);
        UUID providerId = actor.organizationId() != null ? actor.organizationId() : booking.getProviderId();
        if (providerId == null) throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
        boolean initial = "REQUESTED".equals(booking.getStatus()) && "UNALLOCATED".equals(booking.getAllocationStatus());
        boolean hasActiveAllocation = "ALLOCATED".equalsIgnoreCase(booking.getAllocationStatus())
                && booking.getActiveAllocationOperationId() != null;
        boolean reassign = ("ASSIGNED".equals(booking.getStatus()) && "ALLOCATED".equals(booking.getAllocationStatus()))
                || (Set.of("IN_PROGRESS", "WAITING_FOR_PARTS", "REVISION_REQUESTED").contains(booking.getStatus())
                        && !"PENDING".equals(booking.getAllocationStatus())
                        && !"ALLOCATING".equals(booking.getAllocationStatus()));
        if (!initial && !reassign) throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);

        var request = BookingTechnicianAvailabilityRequest.newBuilder()
                .setBookingId(bookingId.toString()).setServiceId(booking.getServiceId().toString())
                .setProviderId(providerId.toString()).setReassign(reassign && hasActiveAllocation);
        if (booking.getDeviceType() != null) request.setDeviceType(booking.getDeviceType());
        if (booking.getPreferredStart() != null) request.setStartsAtIso(booking.getPreferredStart().toString());
        if (booking.getPreferredEnd() != null) request.setEndsAtIso(booking.getPreferredEnd().toString());
        return providerGrpcClient.listBookingTechnicianAvailability(request.build()).getCandidatesList().stream()
                .map(c -> new AssignmentCandidate(c.getTechnicianId(), c.getFullName(), c.getSpecialtiesList(),
                        c.getUnavailableReason()))
                .toList();
    }

    static final int MAX_ISSUE_MEDIA = 5;

    static List<UUID> normalizeIssueMediaIds(List<UUID> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<UUID> distinct = raw.stream().filter(id -> id != null).distinct().toList();
        if (distinct.size() > MAX_ISSUE_MEDIA) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Tối đa " + MAX_ISSUE_MEDIA + " ảnh mô tả sự cố.");
        }
        return distinct;
    }

    @Transactional(readOnly = true)
    public IssueMediaUrlResponse resolveIssueMediaUrl(UUID bookingId, UUID mediaId, ActorContext actor) {
        BookingResponse booking = getBooking(actor, bookingId);
        if (mediaId == null || booking.issueMediaIds() == null || !booking.issueMediaIds().contains(mediaId)) {
            throw new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Issue media not found on this booking.");
        }
        String url = workEvidenceStorage.createSignedUrlForMedia(mediaId, null, null, 300);
        if (url == null || url.isBlank()) {
            throw new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Issue media URL unavailable.");
        }
        return new IssueMediaUrlResponse(mediaId, url);
    }

    public BookingResponse getBooking(ActorContext actor, UUID bookingId) {
        BookingEntity booking = requireBooking(bookingId);
        if (!accessPolicy.isVisible(actor, booking)) {
            throw new DomainException(BookingErrorCode.BOOKING_NOT_FOUND);
        }
        return toBookingResponse(booking);
    }

    @Transactional
    public BookingResponse cancelBooking(
            ActorContext actor,
            UUID bookingId,
            String ifMatchHeader,
            CancelBookingRequest request) {
        BookingEntity booking = lockBookingWithServiceRequestOrder(bookingId);
        accessPolicy.assertCanCancel(actor, booking);
        EtagSupport.verifyIfMatch(ifMatchHeader, booking.getVersion());
        if (!"REQUESTED".equals(booking.getStatus()) && !"ASSIGNED".equals(booking.getStatus())) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
        }
        boolean hasArrived = hasTechnicianArrived(booking);
        if (hasArrived) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Booking cannot be unilaterally cancelled after Technician ARRIVED (BR-ASSIGN-03).");
        }
        String previous = booking.getStatus();
        String reason = request != null && request.reason() != null && !request.reason().isBlank()
                ? request.reason().trim()
                : "Cancelled";
        releaseActiveAllocationIfPresent(booking, reason);
        clearPendingReschedule(booking);
        booking.setStatus("CANCELLED");
        Instant now = Instant.now();
        booking.setUpdatedAt(now);
        BookingEntity saved = bookingRepository.saveAndFlush(booking);
        recordHistory(bookingId, previous, "CANCELLED", actor.userId(), reason);
        if (BookingPurpose.DIAGNOSTIC.name().equals(saved.getPurpose()) && saved.getServiceRequestId() != null) {
            serviceRequestService.syncAfterDiagnosticBookingCancelled(
                    saved.getServiceRequestId(), actor.mode() == AccessMode.ORGANIZATION, reason, now);
        }
        if (BookingPurpose.INSTALLATION.name().equals(saved.getPurpose()) && saved.getOrderLineId() != null) {
            safeReleaseInstallationEntitlement(saved.getOrderLineId(), saved.getId(), reason);
        }
        publishDomainEvent(DomainEventContracts.BOOKING_CANCELLED, saved);
        return toBookingResponse(saved);
    }

    @Transactional
    public BookingResponse requestReschedule(
            ActorContext actor,
            UUID bookingId,
            String ifMatchHeader,
            RescheduleBookingRequest request) {
        Instant now = Instant.now();
        if (request == null || request.preferredStart() == null || request.preferredEnd() == null
                || !request.preferredEnd().isAfter(request.preferredStart())
                || !request.preferredStart().isAfter(now)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "preferredStart must be in the future and preferredEnd must be after preferredStart.");
        }
        BookingEntity booking = bookingRepository.lockById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        assertCustomerOrAssignedOrg(actor, booking);
        EtagSupport.verifyIfMatch(ifMatchHeader, booking.getVersion());
        if (!Set.of("REQUESTED", "ASSIGNED", "WAITING_FOR_PARTS").contains(booking.getStatus())) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
        }
        if ("ASSIGNED".equals(booking.getStatus()) && hasTechnicianArrived(booking)) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Cannot reschedule an ASSIGNED booking after Technician ARRIVED (BR-ASSIGN-03).");
        }
        if (booking.getPendingRescheduleStart() != null || booking.getPendingRescheduleBy() != null) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Booking already has a pending reschedule request awaiting confirmation.");
        }
        if (booking.getRescheduleCount() >= MAX_RESCHEDULES_PER_BOOKING) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Maximum reschedule limit (" + MAX_RESCHEDULES_PER_BOOKING + ") reached for this Booking (D-30).");
        }
        String initiator = actor.mode() == AccessMode.ORGANIZATION ? "PROVIDER" : "CUSTOMER";
        booking.setPendingRescheduleStart(request.preferredStart());
        booking.setPendingRescheduleEnd(request.preferredEnd());
        booking.setPendingRescheduleBy(initiator);
        booking.setPendingRescheduleReason(request.reason() != null ? request.reason().trim() : null);
        booking.setUpdatedAt(now);
        BookingEntity saved = bookingRepository.saveAndFlush(booking);
        recordHistory(bookingId, booking.getStatus(), booking.getStatus(), actor.userId(),
                "Reschedule requested by " + initiator + ": " + (request.reason() != null ? request.reason() : ""));
        publishDomainEvent(DomainEventContracts.BOOKING_RESCHEDULE_REQUESTED, saved);
        return toBookingResponse(saved);
    }

    @Transactional
    public BookingResponse confirmReschedule(
            ActorContext actor,
            UUID bookingId,
            String ifMatchHeader,
            ConfirmRescheduleRequest request) {
        BookingEntity booking = bookingRepository.lockById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        assertCustomerOrAssignedOrg(actor, booking);
        EtagSupport.verifyIfMatch(ifMatchHeader, booking.getVersion());
        if (booking.getPendingRescheduleStart() == null
                || booking.getPendingRescheduleEnd() == null
                || booking.getPendingRescheduleBy() == null) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE, "No pending reschedule request.");
        }
        if (!Set.of("REQUESTED", "ASSIGNED", "WAITING_FOR_PARTS").contains(booking.getStatus())) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Booking in status " + booking.getStatus() + " cannot confirm a reschedule.");
        }
        if ("ASSIGNED".equals(booking.getStatus()) && hasTechnicianArrived(booking)) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Cannot reschedule an ASSIGNED booking after Technician ARRIVED (BR-ASSIGN-03).");
        }
        String responder = actor.mode() == AccessMode.ORGANIZATION ? "PROVIDER" : "CUSTOMER";
        if (!actor.isGlobalAdmin() && responder.equals(booking.getPendingRescheduleBy())) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                    "Counterparty must confirm the reschedule request (BR-ASSIGN-03).");
        }
        Instant now = Instant.now();
        boolean approved = request != null && request.approved();
        if (approved) {
            if (booking.getRescheduleCount() >= MAX_RESCHEDULES_PER_BOOKING) {
                throw new DomainException(CommonErrorCode.CONFLICT,
                        "Maximum reschedule limit (" + MAX_RESCHEDULES_PER_BOOKING + ") reached for this Booking (D-30).");
            }
            if (!booking.getPendingRescheduleEnd().isAfter(booking.getPendingRescheduleStart())
                    || !booking.getPendingRescheduleStart().isAfter(now)) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Pending reschedule window is no longer valid in the future.");
            }
        }
        String previousStatus = booking.getStatus();
        String affectedTechnicianProfileId = booking.getAssignedTechnicianProfileId();
        if (approved) {
            booking.setPreferredStart(booking.getPendingRescheduleStart());
            booking.setPreferredEnd(booking.getPendingRescheduleEnd());
            booking.setRescheduleCount(booking.getRescheduleCount() + 1);
            if ("ASSIGNED".equals(previousStatus)) {
                releaseActiveAllocationIfPresent(booking, "Booking rescheduled");
                booking.setStatus("REQUESTED");
            }
            recordHistory(bookingId, previousStatus, booking.getStatus(), actor.userId(),
                    "Reschedule confirmed by " + responder);
        } else {
            recordHistory(bookingId, previousStatus, previousStatus, actor.userId(),
                    "Reschedule declined by " + responder + ": " + (request != null && request.reason() != null ? request.reason() : ""));
        }
        clearPendingReschedule(booking);
        booking.setUpdatedAt(now);
        BookingEntity saved = bookingRepository.saveAndFlush(booking);
        Map<String, Object> extraData = new LinkedHashMap<>();
        extraData.put("rescheduleResponder", responder);
        if (affectedTechnicianProfileId != null && !affectedTechnicianProfileId.isBlank()) {
            extraData.put("technicianProfileId", affectedTechnicianProfileId);
        }
        publishDomainEvent(
                approved
                        ? DomainEventContracts.BOOKING_RESCHEDULE_CONFIRMED
                        : DomainEventContracts.BOOKING_RESCHEDULE_DECLINED,
                saved,
                false,
                extraData);
        return toBookingResponse(saved);
    }

    @Transactional
    public BookingResponse reportTechnicianNoShow(
            ActorContext actor,
            UUID bookingId,
            String ifMatchHeader,
            ReportNoShowRequest request) {
        BookingEntity booking = lockBookingWithServiceRequestOrder(bookingId);
        if (!actor.isGlobalAdmin() && !booking.getRequesterProfileId().equals(actor.userId())) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        EtagSupport.verifyIfMatch(ifMatchHeader, booking.getVersion());
        if (!"ASSIGNED".equals(booking.getStatus())) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Technician No-Show can only be reported on an ASSIGNED booking.");
        }
        Instant now = Instant.now();
        if (!now.isAfter(booking.getPreferredEnd())) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Technician No-Show can only be reported after preferredEnd has passed (BR-ASSIGN-03).");
        }
        if (hasTechnicianArrived(booking)) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Technician already checked in (ARRIVED).");
        }
        String action = request.resolutionAction().trim().toUpperCase();
        if (!Set.of("CANCEL", "REOPEN_FALLBACK", "RESCHEDULE").contains(action)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "resolutionAction must be CANCEL, REOPEN_FALLBACK, or RESCHEDULE.");
        }
        String reason = request.reason() != null && !request.reason().isBlank()
                ? request.reason().trim()
                : "Technician No-Show";
        releaseActiveAllocationIfPresent(booking, "TECHNICIAN_NO_SHOW: " + reason);
        clearPendingReschedule(booking);
        if (BookingPurpose.DIAGNOSTIC.name().equals(booking.getPurpose())) {
            booking.setQuotedPrice(0L);
        }
        String previous = booking.getStatus();
        if ("RESCHEDULE".equals(action)) {
            booking.setStatus("REQUESTED");
        } else {
            booking.setStatus("CANCELLED");
        }
        booking.setUpdatedAt(now);
        BookingEntity saved = bookingRepository.saveAndFlush(booking);
        recordHistory(bookingId, previous, saved.getStatus(), actor.userId(),
                "[PROVIDER_NO_SHOW_STRIKE][" + action + "] " + reason);
        if ("CANCEL".equals(action)
                && BookingPurpose.INSTALLATION.name().equals(saved.getPurpose())
                && saved.getOrderLineId() != null) {
            safeReleaseInstallationEntitlement(saved.getOrderLineId(), saved.getId(), "TECHNICIAN_NO_SHOW: " + reason);
        }
        publishDomainEvent(DomainEventContracts.BOOKING_TECHNICIAN_NO_SHOW, saved);
        if ("REOPEN_FALLBACK".equals(action) && saved.getServiceRequestId() != null) {
            serviceRequestService.reopenForFallbackAfterNoShow(saved.getServiceRequestId(), reason, now);
        }
        return toBookingResponse(saved);
    }

    private void assertCustomerOrAssignedOrg(ActorContext actor, BookingEntity booking) {
        boolean isOwner = booking.getRequesterProfileId().equals(actor.userId());
        boolean isOrg = actor.mode() == AccessMode.ORGANIZATION
                && actor.organizationId() != null
                && actor.organizationId().equals(booking.getProviderId());
        if (!actor.isGlobalAdmin() && !isOwner && !isOrg) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
    }

    void releaseActiveAllocationIfPresent(BookingEntity booking, String reason) {
        releaseActiveAllocationIfPresent(booking, reason, true);
    }

    void releaseActiveAllocationIfPresent(BookingEntity booking, String reason, boolean clearAssignedTechnician) {
        UUID bookingId = booking.getId();
        Set<UUID> releases = new LinkedHashSet<>();
        if (booking.getActiveAllocationOperationId() != null) {
            releases.add(booking.getActiveAllocationOperationId());
        }
        if (AssignmentStatus.REASSIGNING.name().equals(booking.getAssignmentStatus())) {
            releases.add(autoReassignmentOperationId(bookingId, booking.getAssignmentGeneration()));
        }
        booking.setActiveAllocationOperationId(null);
        for (UUID opId : releases) {
            enqueueAllocationRelease(bookingId, opId, reason);
            Runnable releaseTask = () -> {
                try {
                    providerGrpcClient.releaseBooking(bookingId, opId, reason);
                } catch (Exception e) {
                    log.warn("Release deferred to durable outbox for booking {} op {}", bookingId, opId);
                }
            };
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(
                        new TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                releaseTask.run();
                            }
                        });
            } else {
                releaseTask.run();
            }
        }
        if (clearAssignedTechnician) {
            booking.setAssignedTechnicianId(null);
            booking.setAssignedTechnicianProfileId(null);
            booking.setAssignedTechnicianName(null);
        }
        booking.setAssignmentStatus(AssignmentStatus.UNASSIGNED.name());
        booking.setAssignmentGeneration(booking.getAssignmentGeneration() + 1L);
        booking.setOfferExpiresAt(null);
        booking.setAssignmentCommittedAt(null);
        booking.setAllocationStatus("UNALLOCATED");
    }

    private void enqueueAllocationRelease(UUID bookingId, UUID operationId, String reason) {
        UUID eventId = UUID.randomUUID();
        Instant now = Instant.now();
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(DomainEventContracts.FIELD_EVENT_ID, eventId);
        envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.BOOKING_ALLOCATION_RELEASE_RETRY);
        envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
        envelope.put(DomainEventContracts.FIELD_PRODUCER, "booking-service");
        envelope.put(DomainEventContracts.FIELD_DATA, Map.of("bookingId", bookingId, "operationId", operationId,
                "reason", reason == null ? "RELEASE_RETRY" : reason));
        outboxEventRepository.save(BookingOutboxEventEntity.builder()
                .id(eventId).aggregateType("Booking").aggregateId(bookingId)
                .eventType(DomainEventContracts.BOOKING_ALLOCATION_RELEASE_RETRY)
                .routingKey(DomainEventContracts.BOOKING_ALLOCATION_RELEASE_RETRY)
                .payloadJson(objectMapper.writeValueAsString(envelope)).status(EntityStatus.PENDING.name())
                .retryCount(0).nextAttemptAt(now).createdAt(now).build());
    }

    @Transactional(readOnly = true)
    public void assertCanAppendWorkUpdate(ActorContext actor, UUID bookingId) {
        BookingEntity booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        accessPolicy.assertCanAppendWorkUpdate(actor, booking);
    }

    @Transactional
    public BookingResponse appendWorkUpdate(
            ActorContext actor,
            UUID bookingId,
            String ifMatchHeader,
            CreateWorkUpdateRequest request) {
        return appendWorkUpdate(actor, bookingId, ifMatchHeader, request, null);
    }

    @Transactional
    public BookingResponse appendWorkUpdate(
            ActorContext actor,
            UUID bookingId,
            String ifMatchHeader,
            CreateWorkUpdateRequest request,
            String idempotencyKey) {
        BookingEntity booking = lockBookingWithServiceRequestOrder(bookingId);
        accessPolicy.assertCanAppendWorkUpdate(actor, booking);
        String normalizedIdem = idempotencyKey == null || idempotencyKey.isBlank()
                ? null
                : idempotencyKey.trim();
        if (normalizedIdem != null && request.partOrderLineId() != null) {
            String replayOpId = BookingPartsService.derivePartsClaimOperationId("wu", bookingId, normalizedIdem);
            if (workUpdateRepository.existsByClaimOperationId(replayOpId)) {
                return toBookingResponse(booking);
            }
        }
        EtagSupport.verifyIfMatch(ifMatchHeader, booking.getVersion());
        String kind = request.kind().trim().toUpperCase();
        String previous = booking.getStatus();

        boolean survey = BookingPurpose.DIAGNOSTIC.name().equals(booking.getPurpose());
        boolean finishSurvey = survey && "DIAGNOSED".equals(kind);
        if (survey && Set.of("STARTED", "IN_PROGRESS").contains(kind)) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Thao tác sửa chữa cần thực hiện trên lịch sửa.");
        }
        if (finishSurvey && (booking.getArrivedAt() == null || request.note() == null || request.note().isBlank())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Cần xác nhận đã đến và ghi kết quả khảo sát.");
        }

        switch (kind) {
            case "ARRIVED", "DIAGNOSED", "STARTED", "IN_PROGRESS" -> {
                if (!AssignmentStatus.COMMITTED.name().equalsIgnoreCase(booking.getAssignmentStatus())) {
                    throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                            "Cần nhận ca trước khi bắt đầu công việc. Vui lòng cập nhật ứng dụng nếu chưa có thao tác nhận ca.");
                }
                if (!"ASSIGNED".equals(previous) && !"IN_PROGRESS".equals(previous)) {
                    throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
                }
                if (BookingPurpose.INSTALLATION.name().equals(booking.getPurpose()) && !booking.isProductReady()) {
                    throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                            "Installation cannot start before product delivery.");
                }
                if (BookingPurpose.INSTALLATION.name().equals(booking.getPurpose())
                        && booking.getOrderLineId() != null
                        && !"IN_PROGRESS".equals(previous)) {
                    MarkInstallationLifecycleResponse lifecycleResp = markInstallationLifecycleStrict(
                            booking.getOrderLineId(), booking.getId(), "SERVICE_STARTED", kind);
                    if (lifecycleResp != null && !lifecycleResp.getUpdated()) {
                        throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                                lifecycleResp.getReason().isBlank()
                                        ? "Installation entitlement is no longer active."
                                        : lifecycleResp.getReason());
                    }
                }
                booking.setStatus("IN_PROGRESS");
                clearPendingReschedule(booking);
                if ("ARRIVED".equals(kind) && booking.getArrivedAt() == null) {
                    booking.setArrivedAt(Instant.now());
                }
                recordHistory(bookingId, previous, finishSurvey ? "COMPLETED" : "IN_PROGRESS", actor.userId(),
                        "[" + kind + "] " + (request.note() != null ? request.note() : ""));
            }
            case "NOTE" -> {
                if (!"ASSIGNED".equals(previous) && !"IN_PROGRESS".equals(previous)) {
                    throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
                }
            }
            case "COMPLETED" -> throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Use POST /api/v1/bookings/{id}/complete to submit completion for acceptance.");
            default -> throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }

        Long extraCost = request.extraCost();
        boolean hasExtraCost = extraCost != null && extraCost > 0;
        if (hasExtraCost && (survey || (!"DIAGNOSED".equals(kind) && !"NOTE".equals(kind)))) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }
        String partSource = request.partSource() == null ? null : request.partSource().trim().toUpperCase();
        if (partSource != null && !Set.of("CUSTOMER_SUPPLIED", "PROVIDER_STOCK", "HOMECARE_ORDER").contains(partSource)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }
        if (partSource == null && request.partOrderLineId() != null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }
        Instant now = Instant.now();
        UUID workUpdateId = UUID.randomUUID();
        String stablePartOpKey = normalizedIdem != null
                ? normalizedIdem
                : (booking.getVersion() != null ? "ver:" + booking.getVersion() + ":" + request.partOrderLineId() : null);
        String partsClaimOpId = request.partOrderLineId() != null
                ? BookingPartsService.derivePartsClaimOperationId("wu", bookingId, stablePartOpKey)
                : null;
        String partsClaimAttemptToken = request.partOrderLineId() != null
                ? BookingPartsService.nextPartsAttemptToken()
                : null;
        boolean partsClaimed = false;
        if (request.partOrderLineId() != null) {
            BookingPartsService.claimPartsWithRollbackCompensation(
                    BookingPartsService.PartsClaimCompensationCommand.builder()
                            .commerceGrpcClientProvider(commerceGrpcClientProvider)
                            .outboxRepository(outboxEventRepository)
                            .transactionManager(transactionManager)
                            .objectMapper(objectMapper)
                            .bookingId(bookingId)
                            .orderLineId(request.partOrderLineId())
                            .customerProfileId(booking.getRequesterProfileId())
                            .targetDeviceId(booking.getDeviceId())
                            .quantity(1)
                            .claimOperationId(partsClaimOpId)
                            .attemptToken(partsClaimAttemptToken)
                            .failureReason("WORK_UPDATE_TX_FAILED")
                            .conflictFallbackMessage("Part order line cannot be attributed to this booking.")
                            .build());
            partsClaimed = true;
        }

        try {
            UUID revisedQuotationId = null;
            if (hasExtraCost) {
                revisedQuotationId = quotationService
                        .issueRevisedQuotationForWorkUpdate(booking, extraCost, request.note(), now)
                        .getId();
            }

            WorkUpdateEntity savedUpdate = workUpdateRepository.save(WorkUpdateEntity.builder()
                    .id(workUpdateId)
                    .bookingId(bookingId)
                    .technicianProfileId(actor.userId())
                    .kind(kind)
                    .note(request.note())
                    .partSource(partSource)
                    .partOrderLineId(request.partOrderLineId())
                    .claimOperationId(partsClaimOpId)
                    .extraCost(hasExtraCost ? extraCost : null)
                    .extraCostStatus(hasExtraCost ? "PENDING_APPROVAL" : "NONE")
                    .revisedQuotationId(revisedQuotationId)
                    .createdAt(now)
                    .build());

            List<UUID> evidenceIds = request.evidenceIds();
            if (evidenceIds != null && !evidenceIds.isEmpty()) {
                List<WorkEvidenceEntity> evidenceList = resolveAndReserveEvidence(
                        booking, actor.userId(), MediaPurpose.PRIVATE_IMAGE.name(),
                        "WORK_UPDATE", savedUpdate.getId(), evidenceIds, true, now);
                for (WorkEvidenceEntity ev : evidenceList) {
                    ev.setWorkUpdateId(savedUpdate.getId());
                    ev.setStatus("ATTACHED");
                }
                workEvidenceRepository.saveAll(evidenceList);
            }

            if (finishSurvey) {
                releaseActiveAllocationIfPresent(booking, "COMPLETED", false);
                booking.setStatus("COMPLETED");
                booking.setCompletionSummary(request.note().trim());
                serviceRequestService.markAwaitingQuotationAfterSurvey(booking.getServiceRequestId(), now);
            }
            booking.setUpdatedAt(Instant.now());
            BookingEntity saved = bookingRepository.saveAndFlush(booking);
            return toBookingResponse(saved);
        } catch (RuntimeException ex) {
            if (partsClaimed && !TransactionSynchronizationManager.isSynchronizationActive()) {
                BookingPartsService.compensatePartsClaimRelease(
                        BookingPartsService.PartsReleaseCompensationCommand.builder()
                                .commerceGrpcClientProvider(commerceGrpcClientProvider)
                                .outboxRepository(outboxEventRepository)
                                .transactionManager(transactionManager)
                                .objectMapper(objectMapper)
                                .bookingId(bookingId)
                                .orderLineId(request.partOrderLineId())
                                .claimOperationId(partsClaimOpId)
                                .attemptToken(partsClaimAttemptToken)
                                .queueOnNotFound(false)
                                .reason("WORK_UPDATE_TX_FAILED")
                                .build());
            }
            throw ex;
        }
    }

    List<WorkEvidenceEntity> resolveAndReserveEvidence(
            BookingEntity booking,
            String actorUserId,
            String purpose,
            String entityType,
            UUID entityId,
            List<UUID> requestedIds,
            boolean requireMatchingUploader,
            Instant now) {
        if (requestedIds == null || requestedIds.isEmpty()) {
            return List.of();
        }
        UUID bookingId = booking.getId();
        List<WorkEvidenceEntity> existingResolved = new ArrayList<>(
                workEvidenceRepository.findByIdInAndBookingId(requestedIds, bookingId));
        List<WorkEvidenceEntity> newlyLinked = new ArrayList<>();
        if (existingResolved.size() < requestedIds.size()) {
            java.util.Set<UUID> foundIds = existingResolved.stream().map(WorkEvidenceEntity::getId)
                    .collect(java.util.stream.Collectors.toSet());
            for (UUID candidateId : requestedIds) {
                if (foundIds.contains(candidateId)) {
                    continue;
                }
                WorkEvidenceStoragePort.StoredObject media = workEvidenceStorage.lookupConfirmedMedia(candidateId);
                if (media != null) {
                    WorkEvidenceEntity created = workEvidenceRepository.save(WorkEvidenceEntity.builder()
                            .id(UUID.randomUUID())
                            .bookingId(bookingId)
                            .mediaId(candidateId)
                            .uploaderProfileId(actorUserId)
                            .bucket(media.bucket())
                            .objectKey(media.objectKey())
                            .contentType("image/jpeg")
                            .sizeBytes(1L)
                            .status("UPLOADED")
                            .createdAt(now)
                            .build());
                    newlyLinked.add(created);
                }
            }
        }
        List<WorkEvidenceEntity> resolved = new ArrayList<>(existingResolved.size() + newlyLinked.size());
        resolved.addAll(existingResolved);
        resolved.addAll(newlyLinked);
        if (resolved.size() != requestedIds.size()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "One or more evidence references are invalid.");
        }
        if (requireMatchingUploader) {
            for (WorkEvidenceEntity ev : resolved) {
                if (!actorUserId.equals(ev.getUploaderProfileId())) {
                    throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
                }
            }
        }
        reserveEvidenceList(
                booking, actorUserId, MediaPurpose.PRIVATE_IMAGE.name(),
                entityType, entityId, existingResolved, now);
        reserveEvidenceList(booking, actorUserId, purpose, entityType, entityId, newlyLinked, now);
        return resolved;
    }

    void reserveEvidenceList(
            BookingEntity booking,
            String actorUserId,
            String purpose,
            String entityType,
            UUID entityId,
            List<WorkEvidenceEntity> evidenceList,
            Instant now) {
        List<UUID> mediaIds = evidenceList.stream()
                .filter(ev -> !"ATTACHED".equalsIgnoreCase(ev.getStatus()))
                .map(WorkEvidenceEntity::getMediaId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (!mediaIds.isEmpty()) {
            workEvidenceStorage.reserveAndEnqueueAttached(
                    actorUserId, booking.getProviderId(), purpose, entityType, entityId, mediaIds, now);
        }
    }

    void publishBookingReassignedEvent(
            BookingEntity saved,
            String oldTechnicianProfileId,
            String reason,
            Instant now) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("bookingId", saved.getId().toString());
            payload.put("requesterProfileId", saved.getRequesterProfileId());
            payload.put("serviceName", saved.getServiceName() != null ? saved.getServiceName() : "");
            payload.put("oldTechnicianProfileId", oldTechnicianProfileId != null ? oldTechnicianProfileId : "");
            payload.put("newTechnicianProfileId", saved.getAssignedTechnicianProfileId() != null ? saved.getAssignedTechnicianProfileId() : "");
            payload.put("newTechnicianName", saved.getAssignedTechnicianName() != null ? saved.getAssignedTechnicianName() : "");
            payload.put("reason", reason != null ? reason : "");

            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put(DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString());
            envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.BOOKING_REASSIGNED);
            envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
            envelope.put(DomainEventContracts.FIELD_PRODUCER, "booking-service");
            envelope.put(DomainEventContracts.FIELD_DATA, payload);

            outboxEventRepository.save(BookingOutboxEventEntity.builder()
                    .id(UUID.randomUUID())
                    .aggregateType("Booking")
                    .aggregateId(saved.getId())
                    .eventType(DomainEventContracts.BOOKING_REASSIGNED)
                    .routingKey(DomainEventContracts.BOOKING_REASSIGNED)
                    .payloadJson(objectMapper.writeValueAsString(envelope))
                    .status(EntityStatus.PENDING.name())
                    .createdAt(now)
                    .build());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize booking.reassigned.v1 event", e);
        }
    }

    @Transactional
    public BookingResponse approveExtraCost(
            ActorContext actor,
            UUID bookingId,
            UUID updateId,
            ApproveExtraCostRequest request,
            String ifMatch) {
        BookingEntity booking = bookingRepository.lockById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        if (!booking.getRequesterProfileId().equals(actor.userId())) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        EtagSupport.verifyIfMatch(ifMatch, booking.getVersion());
        WorkUpdateEntity update = workUpdateRepository.findById(updateId)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND));
        if (!bookingId.equals(update.getBookingId()) || !"PENDING_APPROVAL".equals(update.getExtraCostStatus())) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
        }
        Instant now = Instant.now();
        update.setExtraCostStatus(request.approved() ? "APPROVED" : "REJECTED");
        update.setExtraCostApprovedAt(now);
        update.setExtraCostApprovedBy(actor.userId());
        workUpdateRepository.save(update);
        if (update.getRevisedQuotationId() != null) {
            quotationRepository.findById(update.getRevisedQuotationId()).ifPresent(q -> {
                if ("SENT".equals(q.getStatus())) {
                    q.setStatus(request.approved() ? "ACCEPTED" : "REJECTED");
                    if (request.approved()) {
                        q.setAcceptedAt(now);
                    } else {
                        q.setRejectedAt(now);
                        q.setRejectionReason(request.note());
                    }
                    quotationRepository.save(q);
                }
            });
        }
        if (request.approved() && update.getExtraCost() != null && update.getExtraCost() > 0) {
            booking.setQuotedPrice(booking.getQuotedPrice() + update.getExtraCost());
        }
        booking.setUpdatedAt(now);
        BookingEntity saved = bookingRepository.saveAndFlush(booking);
        recordHistory(
                bookingId,
                booking.getStatus(),
                booking.getStatus(),
                actor.userId(),
                request.approved()
                        ? "Approved extra cost " + update.getExtraCost()
                        : "Rejected extra cost: " + (request.note() != null ? request.note() : ""));
        return toBookingResponse(saved);
    }

    @Transactional(readOnly = true)
    public VerifyBookingReviewEligibilityResponse verifyReviewEligibility(
            UUID bookingId,
            String requesterProfileId) {
        return bookingRepository.findById(bookingId)
                .filter(b -> b.getRequesterProfileId().equals(requesterProfileId))
                .map(b -> new VerifyBookingReviewEligibilityResponse(
                        "ACCEPTED".equals(b.getStatus()) && !b.isWarrantyRework(),
                        b.getId(),
                        b.getProviderId(),
                        b.getServiceId(),
                        b.getStatus(),
                        b.getAcceptedAt(),
                        b.isWarrantyRework()))
                .orElseGet(() -> new VerifyBookingReviewEligibilityResponse(
                        false,
                        bookingId,
                        null,
                        null,
                        "NOT_ELIGIBLE",
                        null,
                        false));
    }

    void recordHistory(UUID bookingId, String from, String to, String actorId, String reason) {
        historyRepository.save(BookingHistoryEntry.builder()
                .id(UUID.randomUUID())
                .bookingId(bookingId)
                .fromStatus(from)
                .toStatus(to)
                .actorId(actorId)
                .reason(reason)
                .occurredAt(Instant.now())
                .build());
    }

    private record ClaimedAssignment(
            UUID operationId,
            UUID claimToken,
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd,
            UUID targetProviderId) {}

    // Never add @Transactional here: DB locks must NOT be held across gRPC calls.
    public BookingResponse assignTechnician(ActorContext actor, UUID bookingId, UUID technicianId, String ifMatch) {
        return assignTechnician(actor, null, bookingId, technicianId, null, ifMatch);
    }

    // Never add @Transactional here: DB locks must NOT be held across gRPC calls.
    public BookingResponse assignTechnician(
            ActorContext actor,
            String actorName,
            UUID bookingId,
            UUID technicianId,
            String reason,
            String ifMatch) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        var initialState = tx.execute(status -> {
            var booking = bookingRepository.findById(bookingId)
                    .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
            accessPolicy.assertCanAssign(actor, booking);
            EtagSupport.verifyIfMatch(ifMatch, booking.getVersion());
            boolean isInitial = "REQUESTED".equals(booking.getStatus())
                    && "UNALLOCATED".equals(booking.getAllocationStatus());
            boolean isReassign = "ASSIGNED".equals(booking.getStatus())
                    && "ALLOCATED".equals(booking.getAllocationStatus());
            if (!isInitial && !isReassign) {
                throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
            }
            if (isReassign && technicianId.equals(booking.getAssignedTechnicianId())) {
                throw new DomainException(CommonErrorCode.CONFLICT);
            }
            return isReassign;
        });

        if (Boolean.TRUE.equals(initialState)) {
            return reassignTechnician(tx, actor, actorName, bookingId, technicianId, reason, ifMatch);
        }

        ClaimedAssignment claim = tx.execute(status -> {
            var booking = bookingRepository.lockById(bookingId)
                    .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
            accessPolicy.assertCanAssign(actor, booking);
            EtagSupport.verifyIfMatch(ifMatch, booking.getVersion());
            if (!"REQUESTED".equals(booking.getStatus()) || !"UNALLOCATED".equals(booking.getAllocationStatus())) {
                throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
            }
            Instant now = Instant.now();
            int claimed = bookingRepository.tryClaimForAllocation(bookingId, now);
            if (claimed == 0) {
                throw new DomainException(CommonErrorCode.CONFLICT);
            }
            UUID targetProviderId = booking.getProviderId() != null
                    ? booking.getProviderId()
                    : (actor.mode() == AccessMode.ORGANIZATION ? actor.organizationId() : null);
            UUID operationId = UUID.randomUUID();
            UUID claimToken = UUID.randomUUID();
            attemptRepository.saveAndFlush(AssignmentAttemptEntity.builder()
                    .operationId(operationId)
                    .bookingId(bookingId)
                    .serviceId(booking.getServiceId())
                    .deviceType(booking.getDeviceType())
                    .preferredStart(booking.getPreferredStart())
                    .preferredEnd(booking.getPreferredEnd())
                    .providerId(targetProviderId)
                    .strictProviderMatch(targetProviderId != null)
                    .technicianId(technicianId)
                    .attemptType("ALLOCATE")
                    .reason(reason)
                    .status("ALLOCATING")
                    .claimToken(claimToken)
                    .leaseUntil(now.plusSeconds(15))
                    .retryCount(0)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
            return new ClaimedAssignment(
                    operationId, claimToken, booking.getServiceId(), booking.getDeviceType(),
                    booking.getPreferredStart(), booking.getPreferredEnd(), targetProviderId);
        });

        AllocateTechnicianResponse result;
        try {
            result = providerGrpcClient.assignTechnician(
                    claim.operationId(), bookingId, claim.serviceId(), claim.deviceType(),
                    claim.preferredStart(), claim.preferredEnd(), claim.targetProviderId(), technicianId);
        } catch (Exception ex) {
            tx.executeWithoutResult(status -> {
                Instant now = Instant.now();
                int fenced = attemptRepository.scheduleRetryWithFence(
                        claim.operationId(), claim.claimToken(), "ALLOCATING", "RECONCILIATION_PENDING",
                        now.plusSeconds(5), ex.getMessage(), now);
                if (fenced == 1) {
                    bookingRepository.findById(bookingId).ifPresent(b -> {
                        if ("ALLOCATING".equals(b.getAllocationStatus())) {
                            b.setAllocationStatus("RECONCILIATION_PENDING");
                            b.setUpdatedAt(now);
                            bookingRepository.save(b);
                        }
                    });
                }
            });
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE,
                    "ALLOCATION_UNAVAILABLE", "Technician allocation timed out; reconciliation pending.");
        }

        if (result == null || !result.getAllocated()) {
            String failReason = result != null ? result.getFailureReason() : "ALLOCATION_FAILED";
            tx.executeWithoutResult(status -> {
                Instant now = Instant.now();
                int fenced = attemptRepository.transitionWithFence(
                        claim.operationId(), claim.claimToken(), "ALLOCATING", "FAILED", failReason, now);
                if (fenced == 1) {
                    bookingRepository.findById(bookingId).ifPresent(b -> {
                        if ("ALLOCATING".equals(b.getAllocationStatus())) {
                            b.setAllocationStatus("UNALLOCATED");
                            b.setUpdatedAt(now);
                            bookingRepository.save(b);
                        }
                    });
                }
            });
            String detailMessage = mapAllocationFailureReason(failReason, null);
            throw new DomainException(CommonErrorCode.CONFLICT, detailMessage);
        }

        if (!technicianId.toString().equals(result.getTechnicianId())
                || (claim.targetProviderId() != null && !claim.targetProviderId().toString().equals(result.getProviderId()))) {
            compensateAllocation(tx, bookingId, claim.operationId(), claim.claimToken(), "ALLOCATING", "TECHNICIAN_MISMATCH");
            throw new DomainException(CommonErrorCode.CONFLICT);
        }

        try {
            BookingResponse assigned = tx.execute(status -> {
                Instant now = Instant.now();
                var booking = bookingRepository.lockById(bookingId)
                        .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
                if (!"REQUESTED".equals(booking.getStatus())) {
                    int fenced = attemptRepository.transitionKeepingLease(
                            claim.operationId(), claim.claimToken(), "ALLOCATING", "COMPENSATION_PENDING",
                            now.plusSeconds(15), "BOOKING_NOT_REQUESTED_" + booking.getStatus(), now);
                    if (fenced == 1) {
                        booking.setAllocationStatus("COMPENSATION_PENDING");
                        booking.setUpdatedAt(now);
                        bookingRepository.save(booking);
                    }
                    return null;
                }
                int fenced = attemptRepository.transitionWithFence(
                        claim.operationId(), claim.claimToken(), "ALLOCATING", "ALLOCATED", null, now);
                if (fenced == 0) {
                    throw new DomainException(CommonErrorCode.CONFLICT);
                }
                booking.setProviderId(parseUuidOrNull(result.getProviderId()));
                booking.setAssignedTechnicianId(technicianId);
                removeExcludedTechId(booking, technicianId);
                booking.setAssignedTechnicianProfileId(result.getTechnicianProfileId());
                booking.setAssignedTechnicianName(result.getTechnicianName());
                booking.setStatus("ASSIGNED");
                booking.setAllocationStatus("ALLOCATED");
                String assignStatus = !result.getAssignmentStatus().isBlank()
                        ? result.getAssignmentStatus()
                        : AssignmentStatus.OFFERED.name();
                long assignGen = result.getAssignmentGeneration() > 0
                        ? result.getAssignmentGeneration()
                        : Math.max(1L, booking.getAssignmentGeneration() + 1L);
                booking.setAssignmentStatus(assignStatus);
                booking.setAssignmentGeneration(assignGen);
                booking.setOfferExpiresAt(parseOptionalInstant(result.getOfferExpiresAtIso(),
                        AssignmentStatus.OFFERED.name().equals(assignStatus)
                                ? computeOfferExpiry(booking.getPreferredStart(), now)
                                : null));
                booking.setAssignmentCommittedAt(AssignmentStatus.COMMITTED.name().equals(assignStatus) ? now : null);
                booking.setActiveAllocationOperationId(claim.operationId());
                booking.setUpdatedAt(now);
                var saved = bookingRepository.saveAndFlush(booking);
                sagaRepository.findByBookingId(bookingId).ifPresent(saga -> {
                    saga.setSagaStatus("ALLOCATED");
                    saga.setCurrentStep("COMPLETED");
                    saga.setAssignedTechnicianId(technicianId);
                    saga.setFailureReason(null);
                    saga.setCompletedAt(now);
                    saga.setUpdatedAt(now);
                    sagaRepository.save(saga);
                });
                recordHistory(bookingId, "REQUESTED", "ASSIGNED", actor.userId(), "Manually assigned technician");
                publishDomainEvent(DomainEventContracts.BOOKING_ASSIGNED, saved);
                if (AssignmentStatus.OFFERED.name().equals(assignStatus)) {
                    publishDomainEvent(DomainEventContracts.BOOKING_OFFERED, saved);
                }
                return toBookingResponse(saved);
            });
            if (assigned == null) {
                compensateAllocation(tx, bookingId, claim.operationId(), claim.claimToken(),
                        "COMPENSATION_PENDING", "BOOKING_CANCELLED_DURING_ALLOCATION");
                throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
            }
            return assigned;
        } catch (DomainException ex) {
            if (ex.status() == HttpStatus.CONFLICT || ex.errorCode().equals(BookingErrorCode.BOOKING_INVALID_STATE.name())) {
                throw ex;
            }
            compensateAllocation(tx, bookingId, claim.operationId(), claim.claimToken(), "ALLOCATING", ex.getMessage());
            throw ex;
        } catch (RuntimeException ex) {
            compensateAllocation(tx, bookingId, claim.operationId(), claim.claimToken(), "ALLOCATING", ex.getMessage());
            throw ex;
        }
    }

    private BookingResponse reassignTechnician(
            TransactionTemplate tx,
            ActorContext actor,
            String actorName,
            UUID bookingId,
            UUID newTechnicianId,
            String reason,
            String ifMatch) {
        record ClaimedReassign(
                UUID operationId,
                UUID claimToken,
                UUID targetProviderId,
                UUID serviceId,
                String deviceType,
                UUID previousTechnicianId,
                String previousTechnicianProfileId,
                String previousTechnicianName) {}

        ClaimedReassign claim = tx.execute(status -> {
            var booking = bookingRepository.lockById(bookingId)
                    .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
            accessPolicy.assertCanAssign(actor, booking);
            EtagSupport.verifyIfMatch(ifMatch, booking.getVersion());
            if (!"ASSIGNED".equals(booking.getStatus()) || !"ALLOCATED".equals(booking.getAllocationStatus())) {
                throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
            }
            if (newTechnicianId.equals(booking.getAssignedTechnicianId())) {
                throw new DomainException(CommonErrorCode.CONFLICT);
            }
            Instant now = Instant.now();
            int claimed = bookingRepository.tryClaimForReassignment(bookingId, now);
            if (claimed == 0) {
                throw new DomainException(CommonErrorCode.CONFLICT);
            }
            UUID targetProviderId = booking.getProviderId() != null
                    ? booking.getProviderId()
                    : (actor.mode() == AccessMode.ORGANIZATION ? actor.organizationId() : null);
            UUID operationId = UUID.randomUUID();
            UUID claimToken = UUID.randomUUID();
            attemptRepository.saveAndFlush(AssignmentAttemptEntity.builder()
                    .operationId(operationId)
                    .bookingId(bookingId)
                    .serviceId(booking.getServiceId())
                    .deviceType(booking.getDeviceType())
                    .preferredStart(booking.getPreferredStart())
                    .preferredEnd(booking.getPreferredEnd())
                    .providerId(targetProviderId)
                    .strictProviderMatch(targetProviderId != null)
                    .technicianId(newTechnicianId)
                    .attemptType("REASSIGN")
                    .previousTechnicianId(booking.getAssignedTechnicianId())
                    .previousTechnicianProfileId(booking.getAssignedTechnicianProfileId())
                    .previousTechnicianName(booking.getAssignedTechnicianName())
                    .previousOperationId(booking.getActiveAllocationOperationId())
                    .reason(reason)
                    .status("ALLOCATING")
                    .claimToken(claimToken)
                    .leaseUntil(now.plusSeconds(15))
                    .retryCount(0)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
            return new ClaimedReassign(
                    operationId,
                    claimToken,
                    targetProviderId,
                    booking.getServiceId(),
                    booking.getDeviceType(),
                    booking.getAssignedTechnicianId(),
                    booking.getAssignedTechnicianProfileId(),
                    booking.getAssignedTechnicianName());
        });

        AllocateTechnicianResponse result;
        try {
            result = providerGrpcClient.reassignTechnician(
                    claim.operationId(), bookingId, newTechnicianId, claim.targetProviderId(),
                    reason, claim.serviceId(), claim.deviceType());
        } catch (Exception ex) {
            tx.executeWithoutResult(status -> {
                Instant now = Instant.now();
                int fenced = attemptRepository.scheduleRetryWithFence(
                        claim.operationId(), claim.claimToken(), "ALLOCATING", "RECONCILIATION_PENDING",
                        now.plusSeconds(5), ex.getMessage(), now);
                if (fenced == 1) {
                    bookingRepository.findById(bookingId).ifPresent(b -> {
                        if ("REASSIGNING".equals(b.getAllocationStatus())) {
                            b.setAllocationStatus("RECONCILIATION_PENDING");
                            b.setUpdatedAt(now);
                            bookingRepository.save(b);
                        }
                    });
                }
            });
            throw new DomainException(BookingErrorCode.REASSIGNMENT_UNAVAILABLE);
        }

        if (result == null || !result.getAllocated()) {
            String failReason = result != null ? result.getFailureReason() : "REASSIGNMENT_FAILED";
            tx.executeWithoutResult(status -> {
                Instant now = Instant.now();
                int fenced = attemptRepository.transitionWithFence(
                        claim.operationId(), claim.claimToken(), "ALLOCATING", "FAILED", failReason, now);
                if (fenced == 1) {
                    bookingRepository.findById(bookingId).ifPresent(b -> {
                        if ("REASSIGNING".equals(b.getAllocationStatus())) {
                            b.setAllocationStatus("ALLOCATED");
                            b.setUpdatedAt(now);
                            bookingRepository.save(b);
                        }
                    });
                }
            });
            String detailMessage = mapAllocationFailureReason(failReason, null);
            throw new DomainException(CommonErrorCode.CONFLICT, detailMessage);
        }

        return tx.execute(status -> {
            Instant now = Instant.now();
            var booking = bookingRepository.lockById(bookingId)
                    .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
            if (!"ASSIGNED".equals(booking.getStatus())) {
                throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
            }
            int fenced = attemptRepository.transitionWithFence(
                    claim.operationId(), claim.claimToken(), "ALLOCATING", "ALLOCATED", null, now);
            if (fenced == 0) {
                throw new DomainException(CommonErrorCode.CONFLICT);
            }
            booking.setAssignedTechnicianId(newTechnicianId);
            removeExcludedTechId(booking, newTechnicianId);
            booking.setAssignedTechnicianProfileId(result.getTechnicianProfileId());
            booking.setAssignedTechnicianName(result.getTechnicianName());
            booking.setAllocationStatus("ALLOCATED");
            String nextAssignStatus = !result.getAssignmentStatus().isBlank()
                    ? result.getAssignmentStatus()
                    : AssignmentStatus.OFFERED.name();
            long nextGen = result.getAssignmentGeneration() > 0
                    ? result.getAssignmentGeneration()
                    : Math.max(1L, booking.getAssignmentGeneration() + 1L);
            booking.setAssignmentStatus(nextAssignStatus);
            booking.setAssignmentGeneration(nextGen);
            booking.setOfferExpiresAt(parseOptionalInstant(result.getOfferExpiresAtIso(),
                    AssignmentStatus.OFFERED.name().equals(nextAssignStatus)
                            ? computeOfferExpiry(booking.getPreferredStart(), now)
                            : null));
            booking.setAssignmentCommittedAt(AssignmentStatus.COMMITTED.name().equals(nextAssignStatus) ? now : null);
            booking.setReassignmentReason(reason != null && !reason.isBlank() ? reason.trim() : null);
            booking.setActiveAllocationOperationId(claim.operationId());
            booking.setUpdatedAt(now);
            var saved = bookingRepository.saveAndFlush(booking);
            sagaRepository.findByBookingId(bookingId).ifPresent(saga -> {
                saga.setAssignedTechnicianId(newTechnicianId);
                saga.setUpdatedAt(now);
                sagaRepository.save(saga);
            });
            historyRepository.save(BookingHistoryEntry.builder()
                    .id(UUID.randomUUID())
                    .bookingId(bookingId)
                    .fromStatus("ASSIGNED")
                    .toStatus("ASSIGNED")
                    .actorId(actor.userId())
                    .actorName(actorName)
                    .oldTechnicianId(claim.previousTechnicianId())
                    .newTechnicianId(newTechnicianId)
                    .reason(reason != null && !reason.isBlank() ? reason : "Reassigned technician")
                    .occurredAt(now)
                    .build());

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("bookingId", saved.getId().toString());
            payload.put("serviceName", saved.getServiceName());
            payload.put("requesterProfileId", saved.getRequesterProfileId());
            payload.put("oldTechnicianId", claim.previousTechnicianId() != null ? claim.previousTechnicianId().toString() : "");
            payload.put("oldTechnicianProfileId", claim.previousTechnicianProfileId() == null ? "" : claim.previousTechnicianProfileId());
            payload.put("oldTechnicianName", claim.previousTechnicianName() == null ? "" : claim.previousTechnicianName());
            payload.put("newTechnicianId", newTechnicianId.toString());
            payload.put("newTechnicianProfileId", saved.getAssignedTechnicianProfileId() == null ? "" : saved.getAssignedTechnicianProfileId());
            payload.put("newTechnicianName", saved.getAssignedTechnicianName() == null ? "" : saved.getAssignedTechnicianName());
            payload.put("reason", reason == null ? "" : reason);
            try {
                Map<String, Object> envelope = new LinkedHashMap<>();
                envelope.put(DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString());
                envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.BOOKING_REASSIGNED);
                envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
                envelope.put(DomainEventContracts.FIELD_PRODUCER, "booking-service");
                envelope.put(DomainEventContracts.FIELD_DATA, payload);
                outboxEventRepository.save(BookingOutboxEventEntity.builder()
                        .id(UUID.randomUUID())
                        .aggregateType("Booking")
                        .aggregateId(saved.getId())
                        .eventType(DomainEventContracts.BOOKING_REASSIGNED)
                        .routingKey(DomainEventContracts.BOOKING_REASSIGNED)
                        .payloadJson(objectMapper.writeValueAsString(envelope))
                        .status(EntityStatus.PENDING.name())
                        .createdAt(now)
                        .build());
            } catch (Exception e) {
                throw new IllegalStateException("Failed to serialize booking.reassigned.v1 event", e);
            }
            return toBookingResponse(saved);
        });
    }

    private void compensateAllocation(
            TransactionTemplate tx,
            UUID bookingId,
            UUID operationId,
            UUID claimToken,
            String expectedAttemptStatus,
            String reason) {
        try {
            var rel = providerGrpcClient.releaseBooking(bookingId, operationId, reason);
            if (rel != null && rel.getReleased()) {
                tx.executeWithoutResult(status -> {
                    Instant now = Instant.now();
                    int fenced = attemptRepository.transitionWithFence(
                            operationId, claimToken, expectedAttemptStatus, "COMPENSATED", reason, now);
                    if (fenced == 1) {
                        bookingRepository.findById(bookingId).ifPresent(b -> {
                            if ("COMPENSATION_PENDING".equals(b.getAllocationStatus())) {
                                if (!Set.of("CANCELLED", "ASSIGNED", "IN_PROGRESS", "COMPLETED", "ACCEPTED")
                                        .contains(b.getStatus())) {
                                    b.setStatus("REQUESTED");
                                }
                                b.setAllocationStatus("UNALLOCATED");
                                if (operationId.equals(b.getActiveAllocationOperationId())) {
                                    b.setActiveAllocationOperationId(null);
                                }
                                b.setUpdatedAt(now);
                                bookingRepository.save(b);
                            }
                        });
                    }
                });
                return;
            }
        } catch (Exception releaseEx) {
            log.warn("Immediate ReleaseBooking failed for booking {} op {}: {}", bookingId, operationId, releaseEx.getMessage());
        }
        tx.executeWithoutResult(status -> {
            Instant now = Instant.now();
            int fenced = attemptRepository.scheduleRetryWithFence(
                    operationId, claimToken, expectedAttemptStatus, "COMPENSATION_PENDING",
                    now.plusSeconds(5), reason, now);
            if (fenced == 1) {
                bookingRepository.findById(bookingId).ifPresent(b -> {
                    b.setAllocationStatus("COMPENSATION_PENDING");
                    b.setUpdatedAt(now);
                    bookingRepository.save(b);
                });
            }
        });
    }

    @Transactional
    public BookingResponse linkDeviceToAcceptedBooking(ActorContext actor, UUID bookingId, UUID deviceId) {
        if (deviceId == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "deviceId is required.");
        }
        BookingEntity booking = bookingRepository.lockById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        if (!booking.getRequesterProfileId().equals(actor.userId())) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "Only the booking requester can link a device.");
        }
        if (!BookingStatus.ACCEPTED.name().equalsIgnoreCase(booking.getStatus())) {
            throw new DomainException(
                    BookingErrorCode.BOOKING_INVALID_STATE,
                    "Only ACCEPTED bookings can be retroactively linked to a device.");
        }
        if (booking.getDeviceId() != null) {
            if (booking.getDeviceId().equals(deviceId)) {
                return toBookingResponse(booking);
            }
            throw new DomainException(BookingErrorCode.BOOKING_ALREADY_LINKED_TO_DEVICE);
        }
        String resolvedDeviceType = householdVerificationClient.verifyDeviceOrFallback(
                deviceId, actor.userId(), booking.getDeviceType());
        Instant effectiveAcceptedAt = booking.getAcceptedAt() != null
                ? booking.getAcceptedAt()
                : (booking.getUpdatedAt() != null ? booking.getUpdatedAt() : Instant.now());
        booking.setDeviceId(deviceId);
        if (resolvedDeviceType != null && !resolvedDeviceType.isBlank()) {
            booking.setDeviceType(resolvedDeviceType);
        }
        booking.setAcceptedAt(effectiveAcceptedAt);
        booking.setUpdatedAt(Instant.now());
        BookingEntity saved = bookingRepository.saveAndFlush(booking);
        publishDomainEvent(DomainEventContracts.BOOKING_ACCEPTED, saved, true);
        return toBookingResponse(saved);
    }

    void publishDomainEvent(String eventType, BookingEntity booking) {
        publishDomainEvent(eventType, booking, false, Map.of());
    }

    private void publishDomainEvent(String eventType, BookingEntity booking, boolean retroactiveLink) {
        publishDomainEvent(eventType, booking, retroactiveLink, Map.of());
    }

    private void publishDomainEvent(
            String eventType,
            BookingEntity booking,
            boolean retroactiveLink,
            Map<String, Object> extraData) {
        Instant now = Instant.now();
        UUID eventId = UUID.randomUUID();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("bookingId", booking.getId());
        data.put("providerId", booking.getProviderId());
        data.put("requesterProfileId", booking.getRequesterProfileId());
        data.put("technicianProfileId", booking.getAssignedTechnicianProfileId());
        data.put("serviceName", booking.getServiceName());
        data.put("providerName", booking.getProviderName());
        data.put("serviceCategoryCode", booking.getServiceCategoryCode());
        data.put("serviceCategoryName", booking.getServiceCategoryName());
        data.put("status", booking.getStatus());
        data.put("bookingType", booking.getBookingType());
        data.put("deviceId", booking.getDeviceId());
        data.put("warrantyId", booking.getWarrantyId());
        data.put("purpose", booking.getPurpose());
        data.put("orderId", booking.getOrderId());
        data.put("orderLineId", booking.getOrderLineId());
        if (booking.getPendingRescheduleBy() != null) {
            data.put("pendingRescheduleBy", booking.getPendingRescheduleBy());
        }
        if (extraData != null && !extraData.isEmpty()) {
            data.putAll(extraData);
        }
        if (DomainEventContracts.BOOKING_ACCEPTED.equals(eventType)) {
            Instant acceptedAt = booking.getAcceptedAt() != null ? booking.getAcceptedAt() : now;
            data.put("acceptedAt", acceptedAt.toString());
            data.put("retroactiveLink", retroactiveLink);
        }
        if ("INSTALLATION_COMPLETED".equals(eventType)) {
            List<String> evidenceRefs = workEvidenceRepository.findByBookingId(booking.getId()).stream()
                    .map(e -> e.getId() + ":" + e.getObjectKey())
                    .toList();
            if (evidenceRefs.isEmpty()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Installation completion requires evidence.");
            }
            data.put("completedAt", now);
            data.put("evidenceRefs", evidenceRefs);
            data.put("executorOrgId", booking.getProviderId());
        }

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(DomainEventContracts.FIELD_EVENT_ID, eventId);
        envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, eventType);
        envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
        envelope.put(DomainEventContracts.FIELD_PRODUCER, "booking-service");
        envelope.put("correlationId", booking.getId());
        envelope.put(DomainEventContracts.FIELD_DATA, data);

        String payload;
        try {
            payload = objectMapper.writeValueAsString(envelope);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize booking outbox payload", e);
        }

        outboxEventRepository.save(BookingOutboxEventEntity.builder()
                .id(eventId)
                .aggregateType("Booking")
                .aggregateId(booking.getId())
                .eventType(eventType)
                .routingKey(eventType)
                .payloadJson(payload)
                .status(EntityStatus.PENDING.name())
                .retryCount(0)
                .nextAttemptAt(now)
                .createdAt(now)
                .build());
    }

    private BookingEntity lockBookingWithServiceRequestOrder(UUID bookingId) {
        bookingRepository.findServiceRequestIdById(bookingId)
                .ifPresent(serviceRequestService::lockServiceRequest);
        return bookingRepository.lockById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
    }

    boolean hasTechnicianArrived(BookingEntity booking) {
        return booking.getArrivedAt() != null
                || workUpdateRepository.findByBookingIdOrderByCreatedAtAsc(booking.getId()).stream()
                        .anyMatch(wu -> "ARRIVED".equalsIgnoreCase(wu.getKind()));
    }

    static void clearPendingReschedule(BookingEntity booking) {
        booking.setPendingRescheduleStart(null);
        booking.setPendingRescheduleEnd(null);
        booking.setPendingRescheduleBy(null);
        booking.setPendingRescheduleReason(null);
    }

    private BookingEntity requireBooking(UUID bookingId) {
        return bookingRepository.findById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
    }

    private void safeReleaseInstallationEntitlement(UUID orderLineId, UUID bookingId, String reason) {
        if (orderLineId == null || bookingId == null || commerceGrpcClientProvider == null) {
            return;
        }
        CommerceGrpcClientAdapter client = commerceGrpcClientProvider.getIfAvailable();
        if (client == null) {
            return;
        }
        try {
            client.releaseInstallationEntitlement(orderLineId, bookingId, reason);
        } catch (Exception ex) {
            log.warn("ReleaseInstallationEntitlement failed for line {} booking {}: {}",
                    orderLineId, bookingId, ex.getMessage());
        }
    }

    private MarkInstallationLifecycleResponse markInstallationLifecycleStrict(
            UUID orderLineId, UUID bookingId, String lifecycleStatus, String reason) {
        if (orderLineId == null || bookingId == null || commerceGrpcClientProvider == null) {
            return null;
        }
        CommerceGrpcClientAdapter client = commerceGrpcClientProvider.getIfAvailable();
        if (client == null) {
            return null;
        }
        try {
            return client.markInstallationLifecycle(orderLineId, bookingId, lifecycleStatus, reason);
        } catch (Exception ex) {
            log.warn("MarkInstallationLifecycle({}) failed for line {} booking {}: {}",
                    lifecycleStatus, orderLineId, bookingId, ex.getMessage());
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Unable to verify installation entitlement state with commerce-service.");
        }
    }

    private UUID parseUuidOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (Exception e) {
            return null;
        }
    }

    BookingResponse toBookingResponse(BookingEntity b) {
        return toBookingResponse(
                b,
                historyRepository.findByBookingIdOrderByOccurredAtAsc(b.getId()),
                workUpdateRepository.findByBookingIdOrderByCreatedAtAsc(b.getId()),
                true);
    }

    private BookingResponse toBookingResponse(
            BookingEntity b,
            List<BookingHistoryEntry> historyEntities,
            List<WorkUpdateEntity> updateEntities) {
        return toBookingResponse(b, historyEntities, updateEntities, false);
    }

    private BookingResponse toBookingResponse(
            BookingEntity b,
            List<BookingHistoryEntry> historyEntities,
            List<WorkUpdateEntity> updateEntities,
            boolean includeSignedEvidenceUrls) {
        return responseMapper.toBookingResponse(b, historyEntities, updateEntities, includeSignedEvidenceUrls);
    }

    // Never add @Transactional here: DB locks must NOT be held across gRPC calls.
    public BookingResponse acceptBookingOffer(
            ActorContext actor,
            UUID bookingId,
            OfferDecisionRequest request,
            String ifMatch) {
        record OfferTarget(UUID technicianId, long generation) {}
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        OfferTarget target = tx.execute(status -> {
            BookingEntity booking = bookingRepository.lockById(bookingId)
                    .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
            accessPolicy.assertIsAssignedTechnician(actor, booking);
            EtagSupport.verifyIfMatch(ifMatch, booking.getVersion());
            if (!"ASSIGNED".equals(booking.getStatus())
                    || !Set.of("ALLOCATED", "COMMITTING").contains(booking.getAllocationStatus())) {
                throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
            }
            if (request != null && request.generation() != null
                    && request.generation() != booking.getAssignmentGeneration()) {
                throw new DomainException(BookingErrorCode.STALE_ASSIGNMENT_GENERATION);
            }
            AssignmentStatus currentAssignment = AssignmentStatus.fromNullable(booking.getAssignmentStatus());
            if (currentAssignment == AssignmentStatus.COMMITTED) {
                if (isEmergencyLeavePending(booking)) {
                    throw new DomainException(BookingErrorCode.STALE_ASSIGNMENT_GENERATION,
                            "Kỹ thuật viên đang có lịch nghỉ khẩn cấp.");
                }
                return new OfferTarget(booking.getAssignedTechnicianId(), booking.getAssignmentGeneration());
            }
            if (currentAssignment == AssignmentStatus.PLANNED) {
                throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                        "Phân công đang ở trạng thái dự kiến (PLANNED), chưa đến thời hạn gửi lời mời nhận ca.");
            }
            if (!currentAssignment.isAcceptableOffer()) {
                throw new DomainException(BookingErrorCode.STALE_ASSIGNMENT_GENERATION);
            }
            Instant now = Instant.now();
            if (booking.getOfferExpiresAt() != null && !now.isBefore(booking.getOfferExpiresAt())) {
                throw new DomainException(BookingErrorCode.STALE_ASSIGNMENT_GENERATION,
                        "Yêu cầu nhận ca đã hết hạn phản hồi.");
            }
            // Durable claim before RPC: expiry/decline cannot reclaim an acceptance in flight.
            booking.setAllocationStatus("COMMITTING");
            booking.setUpdatedAt(now);
            bookingRepository.saveAndFlush(booking);
            return new OfferTarget(booking.getAssignedTechnicianId(), booking.getAssignmentGeneration());
        });

        AllocateTechnicianResponse commitResp = providerGrpcClient.commitBookingAllocation(
                bookingId, target.technicianId(), target.generation());
        if (commitResp == null || !commitResp.getAllocated()) {
            String reason = commitResp != null ? commitResp.getFailureReason() : "STALE_ASSIGNMENT_GENERATION";
            EmergencyReassignContext emergencyReassign = null;
            if (commitResp != null) {
                emergencyReassign = tx.execute(status -> {
                    BookingEntity b = bookingRepository.lockById(bookingId).orElse(null);
                    if (b == null || b.getAssignmentGeneration() != target.generation()
                            || !"ASSIGNED".equals(b.getStatus())
                            || !"COMMITTING".equals(b.getAllocationStatus())) {
                        return null;
                    }
                    b.setAllocationStatus("ALLOCATED");
                    if ("OFFER_EXPIRED".equalsIgnoreCase(reason) && b.getOfferExpiresAt() == null) {
                        b.setOfferExpiresAt(Instant.now());
                    }
                    if (isEmergencyLeavePending(b)) {
                        String emgReason = b.getReassignmentReason() != null && !b.getReassignmentReason().isBlank()
                                ? b.getReassignmentReason()
                                : "Kỹ thuật viên nghỉ khẩn cấp";
                        return beginEmergencyReassignmentLocked(b, b.getAssignedTechnicianId(), emgReason, Instant.now());
                    }
                    b.setUpdatedAt(Instant.now());
                    bookingRepository.saveAndFlush(b);
                    return null;
                });
            }
            if (emergencyReassign != null) {
                executeAutoReassignmentStep(
                        tx, bookingId, emergencyReassign.expectedGen(), emergencyReassign.serviceId(),
                        emergencyReassign.deviceType(), emergencyReassign.preferredStart(),
                        emergencyReassign.preferredEnd(), emergencyReassign.providerId(),
                        emergencyReassign.serviceAreaCode(), emergencyReassign.excludedTechIds(),
                        emergencyReassign.reason(), "SYSTEM_EMERGENCY_LEAVE");
            }
            throw new DomainException(BookingErrorCode.STALE_ASSIGNMENT_GENERATION, reason);
        }

        record AcceptCommitOutcome(BookingResponse response, EmergencyReassignContext emergencyReassign) {}
        AcceptCommitOutcome commitOutcome = tx.execute(status -> {
            BookingEntity booking = bookingRepository.lockById(bookingId)
                    .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
            AssignmentStatus currentAssignment = AssignmentStatus.fromNullable(booking.getAssignmentStatus());
            if (booking.getAssignmentGeneration() != target.generation()
                    || !"ASSIGNED".equals(booking.getStatus())
                    || !Set.of("ALLOCATED", "COMMITTING").contains(booking.getAllocationStatus())
                    || !target.technicianId().equals(booking.getAssignedTechnicianId())
                    || (!currentAssignment.isAcceptableOffer() && currentAssignment != AssignmentStatus.COMMITTED)) {
                throw new DomainException(BookingErrorCode.STALE_ASSIGNMENT_GENERATION);
            }
            Instant now = Instant.now();
            if (isEmergencyLeavePending(booking)) {
                String emgReason = booking.getReassignmentReason() != null && !booking.getReassignmentReason().isBlank()
                        ? booking.getReassignmentReason()
                        : "Kỹ thuật viên nghỉ khẩn cấp";
                EmergencyReassignContext emgCtx = beginEmergencyReassignmentLocked(
                        booking, booking.getAssignedTechnicianId(), emgReason, now);
                return new AcceptCommitOutcome(null, emgCtx);
            }
            if (currentAssignment == AssignmentStatus.COMMITTED) {
                return new AcceptCommitOutcome(toBookingResponse(booking), null);
            }
            booking.setAllocationStatus("ALLOCATED");
            booking.setAssignmentStatus(AssignmentStatus.COMMITTED.name());
            booking.setAssignmentCommittedAt(now);
            booking.setOfferExpiresAt(null);
            booking.setUpdatedAt(now);
            BookingEntity saved = bookingRepository.saveAndFlush(booking);
            recordHistory(bookingId, "ASSIGNED", "ASSIGNED", actor.userId(), "Technician accepted job offer");
            publishDomainEvent(DomainEventContracts.BOOKING_OFFER_COMMITTED, saved, false,
                    Map.of("technicianName", saved.getAssignedTechnicianName() == null ? "" : saved.getAssignedTechnicianName()));
            return new AcceptCommitOutcome(toBookingResponse(saved), null);
        });
        if (commitOutcome != null && commitOutcome.emergencyReassign() != null) {
            EmergencyReassignContext emgCtx = commitOutcome.emergencyReassign();
            executeAutoReassignmentStep(
                    tx, bookingId, emgCtx.expectedGen(), emgCtx.serviceId(),
                    emgCtx.deviceType(), emgCtx.preferredStart(),
                    emgCtx.preferredEnd(), emgCtx.providerId(),
                    emgCtx.serviceAreaCode(), emgCtx.excludedTechIds(),
                    emgCtx.reason(), "SYSTEM_EMERGENCY_LEAVE");
            throw new DomainException(BookingErrorCode.STALE_ASSIGNMENT_GENERATION,
                    "Kỹ thuật viên đang có lịch nghỉ khẩn cấp.");
        }
        return commitOutcome != null ? commitOutcome.response() : null;
    }

    // Never add @Transactional here: DB locks must NOT be held across gRPC calls.
    public BookingResponse declineBookingOffer(
            ActorContext actor,
            UUID bookingId,
            OfferDecisionRequest request,
            String ifMatch) {
        String reason = request != null && request.reason() != null && !request.reason().isBlank()
                ? request.reason().trim()
                : "Kỹ thuật viên từ chối ca";
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        record DeclineContext(
                UUID serviceId,
                String deviceType,
                Instant preferredStart,
                Instant preferredEnd,
                UUID providerId,
                String serviceAreaCode,
                Set<UUID> excludedTechIds,
                long expectedGen) {}

        DeclineContext ctx = tx.execute(status -> {
            BookingEntity booking = bookingRepository.lockById(bookingId)
                    .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
            accessPolicy.assertCanAppendWorkUpdate(actor, booking);
            EtagSupport.verifyIfMatch(ifMatch, booking.getVersion());
            if (!"ASSIGNED".equals(booking.getStatus())
                    || !"ALLOCATED".equals(booking.getAllocationStatus())
                    || !AssignmentStatus.fromNullable(booking.getAssignmentStatus()).isDeclinable()) {
                throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
            }
            if (request != null && request.generation() != null
                    && request.generation() != booking.getAssignmentGeneration()) {
                throw new DomainException(BookingErrorCode.STALE_ASSIGNMENT_GENERATION);
            }
            Instant now = Instant.now();
            UUID declinedTechId = booking.getAssignedTechnicianId();
            Set<UUID> excluded = parseExcludedTechIds(booking.getDeclinedTechnicianIds());
            if (declinedTechId != null) {
                excluded.add(declinedTechId);
            }
            booking.setDeclinedTechnicianIds(joinExcludedTechIds(excluded));
            booking.setAssignmentStatus(AssignmentStatus.REASSIGNING.name());
            booking.setAllocationStatus("REASSIGNING");
            booking.setAssignmentGeneration(booking.getAssignmentGeneration() + 1L);
            booking.setReassignmentReason(reason);
            booking.setOfferExpiresAt(null);
            booking.setUpdatedAt(now);
            BookingEntity saved = bookingRepository.saveAndFlush(booking);
            recordHistory(bookingId, "ASSIGNED", "ASSIGNED", actor.userId(), "Technician declined offer: " + reason);
            publishDomainEvent(DomainEventContracts.BOOKING_OFFER_DECLINED, saved, false, Map.of("reason", reason));
            return new DeclineContext(
                    saved.getServiceId(),
                    saved.getDeviceType(),
                    saved.getPreferredStart(),
                    saved.getPreferredEnd(),
                    saved.getProviderId(),
                    joinAreaCodes(saved.getProvinceCode(), saved.getWardCode()),
                    excluded,
                    saved.getAssignmentGeneration());
        });

        return executeAutoReassignmentStep(
                tx, bookingId, ctx.expectedGen(), ctx.serviceId(), ctx.deviceType(),
                ctx.preferredStart(), ctx.preferredEnd(), ctx.providerId(),
                ctx.serviceAreaCode(), ctx.excludedTechIds(), reason, actor.userId());
    }

    // Never add @Transactional here: DB locks must NOT be held across gRPC calls.
    public void handleExpiredOffer(UUID bookingId, long expectedGeneration) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        record ExpiryContext(
                UUID serviceId,
                String deviceType,
                Instant preferredStart,
                Instant preferredEnd,
                UUID providerId,
                String serviceAreaCode,
                Set<UUID> excludedTechIds,
                long expectedGen) {}

        ExpiryContext ctx = tx.execute(status -> {
            BookingEntity booking = bookingRepository.lockById(bookingId).orElse(null);
            if (booking == null
                    || !"ASSIGNED".equals(booking.getStatus())
                    || !"ALLOCATED".equals(booking.getAllocationStatus())
                    || !AssignmentStatus.OFFERED.name().equalsIgnoreCase(booking.getAssignmentStatus())
                    || booking.getAssignmentGeneration() != expectedGeneration) {
                return null;
            }
            Instant now = Instant.now();
            if (booking.getOfferExpiresAt() != null && booking.getOfferExpiresAt().isAfter(now)) {
                return null;
            }
            Set<UUID> excluded = parseExcludedTechIds(booking.getDeclinedTechnicianIds());
            if (booking.getAssignedTechnicianId() != null) {
                excluded.add(booking.getAssignedTechnicianId());
            }
            booking.setDeclinedTechnicianIds(joinExcludedTechIds(excluded));
            booking.setAssignmentStatus(AssignmentStatus.REASSIGNING.name());
            booking.setAllocationStatus("REASSIGNING");
            booking.setAssignmentGeneration(booking.getAssignmentGeneration() + 1L);
            booking.setReassignmentReason("Kỹ thuật viên quá hạn phản hồi nhận ca");
            booking.setOfferExpiresAt(null);
            booking.setUpdatedAt(now);
            BookingEntity saved = bookingRepository.saveAndFlush(booking);
            recordHistory(bookingId, "ASSIGNED", "ASSIGNED", "SYSTEM_OFFER_TIMEOUT",
                    "Offer expired after response deadline; triggering reassignment");
            publishDomainEvent(DomainEventContracts.BOOKING_REASSIGNING, saved);
            return new ExpiryContext(
                    saved.getServiceId(),
                    saved.getDeviceType(),
                    saved.getPreferredStart(),
                    saved.getPreferredEnd(),
                    saved.getProviderId(),
                    joinAreaCodes(saved.getProvinceCode(), saved.getWardCode()),
                    excluded,
                    saved.getAssignmentGeneration());
        });

        if (ctx != null) {
            executeAutoReassignmentStep(
                    tx, bookingId, ctx.expectedGen(), ctx.serviceId(), ctx.deviceType(),
                    ctx.preferredStart(), ctx.preferredEnd(), ctx.providerId(),
                    ctx.serviceAreaCode(), ctx.excludedTechIds(),
                    "Kỹ thuật viên quá hạn phản hồi", "SYSTEM_OFFER_TIMEOUT");
        }
    }

    private BookingResponse executeAutoReassignmentStep(
            TransactionTemplate tx,
            UUID bookingId,
            long expectedGen,
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd,
            UUID providerId,
            String serviceAreaCode,
            Set<UUID> excludedTechIds,
            String reason,
            String actorId) {
        BookingEntity current = requireBooking(bookingId);
        if (current.getAssignmentGeneration() != expectedGen || !"ASSIGNED".equals(current.getStatus())
                || !"REASSIGNING".equals(current.getAssignmentStatus())) {
            return toBookingResponse(current);
        }
        if ("REASSIGN_RELEASE".equals(current.getAllocationStatus())) {
            return releaseUnfulfillableAssignment(tx, bookingId, expectedGen, reason, actorId);
        }
        if (!"REASSIGNING".equals(current.getAllocationStatus())) {
            return toBookingResponse(current);
        }
        Instant nowBefore = Instant.now();
        Instant cutoffInstant = preferredStart.minus(assignmentPolicy.getReassignCutoffMinutes(), ChronoUnit.MINUTES);
        if (!nowBefore.isBefore(cutoffInstant)) {
            return releaseUnfulfillableAssignment(tx, bookingId, expectedGen, reason, actorId);
        }

        Instant nextOfferExpiry = computeOfferExpiry(preferredStart, nowBefore);
        AllocateTechnicianResponse reassignResp = null;
        try {
            reassignResp = providerGrpcClient.reassignBookingAuto(
                    bookingId, serviceId, deviceType, preferredStart, preferredEnd,
                    providerId, serviceAreaCode, excludedTechIds, reason, nextOfferExpiry, expectedGen);
        } catch (Exception ex) {
            log.warn("gRPC ReassignBookingAuto failed for {}: {}", bookingId, ex.getMessage());
            return tx.execute(status -> {
                BookingEntity b = bookingRepository.lockById(bookingId).orElseThrow();
                if (b.getAssignmentGeneration() == expectedGen && "ASSIGNED".equals(b.getStatus())
                        && AssignmentStatus.REASSIGNING.name().equals(b.getAssignmentStatus())) {
                    b.setUpdatedAt(Instant.now());
                }
                return toBookingResponse(bookingRepository.saveAndFlush(b));
            });
        }

        if (reassignResp != null && !reassignResp.getAllocated()
                && "INFEASIBLE".equalsIgnoreCase(reassignResp.getOutcomeStatus())) {
            return releaseUnfulfillableAssignment(tx, bookingId, expectedGen, reason, actorId);
        }
        if (reassignResp != null && !reassignResp.getAllocated()
                && "STALE_ASSIGNMENT_GENERATION".equalsIgnoreCase(reassignResp.getFailureReason())) {
            return reconcileReassigningFromProviderSnapshot(tx, bookingId, expectedGen, reason, actorId);
        }
        final AllocateTechnicianResponse resp = reassignResp;
        return tx.execute(status -> {
            Instant now = Instant.now();
            BookingEntity booking = bookingRepository.lockById(bookingId)
                    .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
            if (booking.getAssignmentGeneration() != expectedGen || !"ASSIGNED".equals(booking.getStatus())
                    || !"REASSIGNING".equals(booking.getAllocationStatus())
                    || !AssignmentStatus.REASSIGNING.name().equals(booking.getAssignmentStatus())) {
                return toBookingResponse(booking);
            }
            if (resp != null && resp.getAllocated()) {
                if (resp.getAssignmentGeneration() != expectedGen) {
                    return toBookingResponse(booking);
                }
                String oldTechProfileId = booking.getAssignedTechnicianProfileId();
                UUID newTechId = parseUuidOrNull(resp.getTechnicianId());
                long nextGen = resp.getAssignmentGeneration();
                Instant expiry = parseOptionalInstant(resp.getOfferExpiresAtIso(), nextOfferExpiry);
                booking.setStatus("ASSIGNED");
                booking.setAllocationStatus("ALLOCATED");
                booking.setAssignmentStatus(AssignmentStatus.OFFERED.name());
                booking.setAssignmentGeneration(nextGen);
                booking.setOfferExpiresAt(expiry);
                booking.setAssignmentCommittedAt(null);
                booking.setActiveAllocationOperationId(autoReassignmentOperationId(bookingId, nextGen));
                booking.setAssignedTechnicianId(newTechId);
                booking.setAssignedTechnicianProfileId(resp.getTechnicianProfileId());
                booking.setAssignedTechnicianName(resp.getTechnicianName());
                booking.setUpdatedAt(now);
                BookingEntity saved = bookingRepository.saveAndFlush(booking);
                applySwappedAllocationsLocked(resp.getSwappedAllocationsList(), now);
                recordHistory(bookingId, "ASSIGNED", "ASSIGNED", actorId,
                        "Auto-reassigned to technician " + resp.getTechnicianName());
                publishBookingReassignedEvent(saved, oldTechProfileId, reason, now);
                publishDomainEvent(DomainEventContracts.BOOKING_OFFERED, saved);
                return toBookingResponse(saved);
            }

            if (resp == null || "UNKNOWN".equalsIgnoreCase(resp.getOutcomeStatus())) {
                booking.setAssignmentStatus(AssignmentStatus.REASSIGNING.name());
                booking.setUpdatedAt(now);
                return toBookingResponse(bookingRepository.saveAndFlush(booking));
            }

            // Release is performed outside this transaction by the next recovery pass at cutoff.
            // A failed bounded plan retains the old Provider allocation for safe retry.
            booking.setUpdatedAt(now);
            return toBookingResponse(bookingRepository.saveAndFlush(booking));
        });
    }

    private BookingResponse releaseUnfulfillableAssignment(TransactionTemplate tx, UUID bookingId,
            long expectedGen, String reason, String actorId) {
        Boolean claimed = tx.execute(status -> {
            var booking = bookingRepository.lockById(bookingId).orElseThrow();
            if (booking.getAssignmentGeneration() != expectedGen || !"ASSIGNED".equals(booking.getStatus())
                    || !"REASSIGNING".equals(booking.getAssignmentStatus())
                    || !Set.of("REASSIGNING", "REASSIGN_RELEASE").contains(booking.getAllocationStatus())) {
                return false;
            }
            booking.setAllocationStatus("REASSIGN_RELEASE");
            booking.setUpdatedAt(Instant.now());
            bookingRepository.saveAndFlush(booking);
            return true;
        });
        if (!Boolean.TRUE.equals(claimed)) {
            return toBookingResponse(requireBooking(bookingId));
        }
        try {
            var released = providerGrpcClient.releaseBooking(bookingId, null, "REASSIGN_UNFULFILLABLE", expectedGen);
            if (released != null && released.getReleased()) {
                return tx.execute(status -> markBookingUnfulfillable(bookingId, expectedGen, reason, actorId,
                        "Không thể tiếp tục điều phối trong thời hạn cho phép"));
            }
            if (released != null) {
                return reconcileReassigningFromProviderSnapshot(tx, bookingId, expectedGen, reason, actorId);
            }
        } catch (Exception ex) {
            log.warn("Assignment release deferred booking {} gen {}", bookingId, expectedGen);
        }
        return toBookingResponse(requireBooking(bookingId));
    }

    private BookingResponse reconcileReassigningFromProviderSnapshot(
            TransactionTemplate tx,
            UUID bookingId,
            long expectedGen,
            String reason,
            String actorId) {
        var snap = providerGrpcClient.getBookingAllocation(bookingId);
        if (snap == null) {
            return toBookingResponse(requireBooking(bookingId));
        }
        if (!snap.getFound()) {
            return tx.execute(status -> {
                var booking = bookingRepository.lockById(bookingId)
                        .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
                if (booking.getAssignmentGeneration() == expectedGen
                        && "ASSIGNED".equals(booking.getStatus())
                        && AssignmentStatus.REASSIGNING.name().equals(booking.getAssignmentStatus())) {
                    booking.setAllocationStatus("REASSIGN_RELEASE");
                    bookingRepository.saveAndFlush(booking);
                    return markBookingUnfulfillable(bookingId, expectedGen, reason, actorId,
                            "Đã đồng bộ giải phóng phân công từ Provider");
                }
                return toBookingResponse(booking);
            });
        }
        return tx.execute(status -> {
            Instant now = Instant.now();
            BookingEntity booking = bookingRepository.lockById(bookingId)
                    .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
            if (booking.getAssignmentGeneration() != expectedGen
                    || !"ASSIGNED".equals(booking.getStatus())
                    || !AssignmentStatus.REASSIGNING.name().equals(booking.getAssignmentStatus())
                    || !Set.of("REASSIGNING", "REASSIGN_RELEASE").contains(booking.getAllocationStatus())) {
                return toBookingResponse(booking);
            }
            boolean providerCommitted = AssignmentStatus.COMMITTED.name().equalsIgnoreCase(snap.getAssignmentStatus());
            if (snap.getAssignmentGeneration() < expectedGen && !providerCommitted) {
                return toBookingResponse(booking);
            }
            String oldTechProfileId = booking.getAssignedTechnicianProfileId();
            String nextStatus = !snap.getAssignmentStatus().isBlank()
                    ? snap.getAssignmentStatus()
                    : AssignmentStatus.OFFERED.name();
            booking.setAssignedTechnicianId(parseUuidOrNull(snap.getTechnicianId()));
            booking.setAssignedTechnicianProfileId(snap.getTechnicianProfileId());
            booking.setAssignedTechnicianName(snap.getTechnicianName());
            booking.setAllocationStatus("ALLOCATED");
            booking.setAssignmentStatus(nextStatus);
            booking.setAssignmentGeneration(Math.max(expectedGen, snap.getAssignmentGeneration()));
            booking.setOfferExpiresAt(providerCommitted
                    ? null
                    : parseOptionalInstant(snap.getOfferExpiresAtIso(), booking.getOfferExpiresAt()));
            booking.setAssignmentCommittedAt(providerCommitted ? now : null);
            booking.setUpdatedAt(now);
            BookingEntity saved = bookingRepository.saveAndFlush(booking);
            recordHistory(bookingId, "ASSIGNED", "ASSIGNED", actorId,
                    "Reconciled assignment from Provider generation " + saved.getAssignmentGeneration());
            if (oldTechProfileId == null || !oldTechProfileId.equals(saved.getAssignedTechnicianProfileId())) {
                publishBookingReassignedEvent(saved, oldTechProfileId, reason, now);
            }
            if (providerCommitted) {
                publishDomainEvent(DomainEventContracts.BOOKING_OFFER_COMMITTED, saved);
            } else if (AssignmentStatus.OFFERED.name().equals(nextStatus)) {
                publishDomainEvent(DomainEventContracts.BOOKING_OFFERED, saved);
            }
            return toBookingResponse(saved);
        });
    }

    private BookingResponse markBookingUnfulfillable(
            UUID bookingId,
            long expectedGen,
            String reason,
            String actorId,
            String historyNote) {
        Instant now = Instant.now();
        BookingEntity booking = bookingRepository.lockById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        if (booking.getAssignmentGeneration() != expectedGen || !"ASSIGNED".equals(booking.getStatus())
                || !"REASSIGN_RELEASE".equals(booking.getAllocationStatus())
                || !AssignmentStatus.REASSIGNING.name().equals(booking.getAssignmentStatus())) {
            return toBookingResponse(booking);
        }
        booking.setStatus("REQUESTED");
        booking.setAllocationStatus("UNALLOCATED");
        booking.setAssignmentStatus(AssignmentStatus.UNFULFILLABLE.name());
        // The reserved generation already fenced the withdrawn offer; do not invent another Provider generation.
        booking.setAssignmentGeneration(expectedGen);
        booking.setAssignedTechnicianId(null);
        booking.setAssignedTechnicianProfileId(null);
        booking.setAssignedTechnicianName(null);
        booking.setOfferExpiresAt(null);
        booking.setAssignmentCommittedAt(null);
        booking.setReassignmentReason(reason);
        booking.setUpdatedAt(now);
        BookingEntity saved = bookingRepository.saveAndFlush(booking);
        recordHistory(bookingId, "ASSIGNED", "REQUESTED", actorId, historyNote);
        publishDomainEvent(DomainEventContracts.BOOKING_UNFULFILLABLE, saved, false,
                Map.of("reason", reason == null ? "" : reason));
        return toBookingResponse(saved);
    }

    // Never add @Transactional here: DB locks must NOT be held across gRPC calls.
    public BookingResponse freeRescheduleUnfulfillable(
            ActorContext actor,
            UUID bookingId,
            FreeRescheduleRequest request,
            String ifMatch) {
        Instant nowBefore = Instant.now();
        if (request == null || request.preferredStart() == null || request.preferredEnd() == null
                || !request.preferredEnd().isAfter(request.preferredStart())
                || !request.preferredStart().isAfter(nowBefore)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Khung giờ mới phải lớn hơn thời điểm hiện tại và giờ kết thúc sau giờ bắt đầu.");
        }

        BookingEntity precheck = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        if (!precheck.getRequesterProfileId().equals(actor.userId()) && !actor.isGlobalAdmin()) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                    "Chỉ khách hàng đặt lịch mới có quyền đổi lịch miễn phí.");
        }

        VerifyOfferingResponse offering = providerGrpcClient.verifyOffering(precheck.getServiceId());
        if (offering == null || !offering.getActive()) {
            throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE);
        }
        boolean isWarrantyClaim = BookingPurpose.WARRANTY_REWORK.name().equalsIgnoreCase(precheck.getPurpose());
        boolean isQuoteRequired = "QUOTE_REQUIRED".equalsIgnoreCase(offering.getPriceType());
        int durationMins = offering.getEstimatedDurationMinutes() > 0 ? offering.getEstimatedDurationMinutes() : 60;
        Instant effectiveEnd = (!isWarrantyClaim && !isQuoteRequired) || request.preferredEnd() == null
                ? request.preferredStart().plus(durationMins, ChronoUnit.MINUTES)
                : request.preferredEnd();
        if (!effectiveEnd.isAfter(request.preferredStart())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Khung giờ mới không hợp lệ theo thời lượng dịch vụ.");
        }

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        record FreeRescheduleContext(
                UUID operationId,
                UUID claimToken,
                UUID serviceId,
                String deviceType,
                UUID providerId,
                String serviceAreaCode,
                long expectedGen,
                long targetGen) {}

        FreeRescheduleContext ctx = tx.execute(status -> {
            BookingEntity booking = bookingRepository.lockById(bookingId)
                    .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
            if (!booking.getRequesterProfileId().equals(actor.userId()) && !actor.isGlobalAdmin()) {
                throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                        "Chỉ khách hàng đặt lịch mới có quyền đổi lịch miễn phí.");
            }
            EtagSupport.verifyIfMatch(ifMatch, booking.getVersion());
            if (!AssignmentStatus.UNFULFILLABLE.name().equalsIgnoreCase(booking.getAssignmentStatus())
                    || !"REQUESTED".equals(booking.getStatus())) {
                throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                        "Đổi lịch miễn phí chỉ áp dụng khi hệ thống chưa tìm được kỹ thuật viên thay thế.");
            }
            if (!"UNALLOCATED".equalsIgnoreCase(booking.getAllocationStatus())) {
                throw new DomainException(CommonErrorCode.CONFLICT,
                        "Yêu cầu đổi lịch đang được xử lý. Vui lòng thử lại sau giây lát.");
            }
            Instant claimNow = Instant.now();
            long expectedGen = booking.getAssignmentGeneration();
            long targetGen = expectedGen + 1L;
            UUID operationId = UUID.randomUUID();
            UUID claimToken = UUID.randomUUID();
            attemptRepository.saveAndFlush(AssignmentAttemptEntity.builder()
                    .operationId(operationId)
                    .bookingId(bookingId)
                    .serviceId(booking.getServiceId())
                    .deviceType(booking.getDeviceType())
                    .preferredStart(request.preferredStart())
                    .preferredEnd(effectiveEnd)
                    .providerId(booking.getProviderId())
                    .strictProviderMatch(true)
                    .attemptType("FREE_RESCHEDULE")
                    .reason(request.reason() != null ? request.reason().trim() : "free-resched:" + targetGen)
                    .status("ALLOCATING")
                    .claimToken(claimToken)
                    .leaseUntil(claimNow.plusSeconds(15))
                    .retryCount(0)
                    .createdAt(claimNow)
                    .updatedAt(claimNow)
                    .build());
            booking.setAllocationStatus("ALLOCATING");
            booking.setActiveAllocationOperationId(operationId);
            booking.setUpdatedAt(claimNow);
            bookingRepository.saveAndFlush(booking);
            sagaRepository.findByBookingId(bookingId).ifPresent(saga -> {
                saga.setSagaStatus("ALLOCATING");
                saga.setCurrentStep("FREE_RESCHEDULE");
                saga.setFailureReason(null);
                saga.setCompensationReason(null);
                saga.setUpdatedAt(claimNow);
                sagaRepository.save(saga);
            });
            return new FreeRescheduleContext(
                    operationId,
                    claimToken,
                    booking.getServiceId(),
                    booking.getDeviceType(),
                    booking.getProviderId(),
                    joinAreaCodes(booking.getProvinceCode(), booking.getWardCode()),
                    expectedGen,
                    targetGen);
        });

        String intentId = "free-resched:" + bookingId + ":" + ctx.operationId();
        Instant offerExpiry = computeOfferExpiry(request.preferredStart(), nowBefore);
        AllocateTechnicianResponse alloc = null;
        Exception rpcError = null;
        try {
            ProviderGrpcClientAdapter.setAllocationHints(ctx.serviceAreaCode(), offerExpiry, ctx.targetGen());
            alloc = providerGrpcClient.allocateTechnician(
                    ctx.operationId(), intentId, bookingId, ctx.serviceId(), ctx.deviceType(),
                    request.preferredStart(), effectiveEnd, ctx.providerId(), true);
        } catch (Exception ex) {
            rpcError = ex;
        } finally {
            ProviderGrpcClientAdapter.clearAllocationHints();
        }

        if (rpcError != null) {
            String errMsg = rpcError.getMessage();
            tx.executeWithoutResult(status -> {
                Instant now = Instant.now();
                int fenced = attemptRepository.scheduleRetryWithFence(
                        ctx.operationId(), ctx.claimToken(), "ALLOCATING", "RECONCILIATION_PENDING",
                        now.plusSeconds(5), errMsg, now);
                if (fenced == 1) {
                    bookingRepository.lockById(bookingId).ifPresent(b -> {
                        if ("ALLOCATING".equals(b.getAllocationStatus())
                                && ctx.operationId().equals(b.getActiveAllocationOperationId())) {
                            b.setAllocationStatus("RECONCILIATION_PENDING");
                            b.setUpdatedAt(now);
                            bookingRepository.save(b);
                        }
                    });
                    sagaRepository.findByBookingId(bookingId).ifPresent(saga -> {
                        saga.setSagaStatus("RECONCILIATION_PENDING");
                        saga.setCurrentStep("RECONCILE_FREE_RESCHEDULE");
                        saga.setFailureReason(errMsg);
                        saga.setUpdatedAt(now);
                        sagaRepository.save(saga);
                    });
                }
            });
            throw new DomainException(BookingErrorCode.ALLOCATION_UNKNOWN, errMsg);
        }

        if (alloc == null || !alloc.getAllocated()) {
            boolean unknown = alloc != null && "UNKNOWN".equalsIgnoreCase(alloc.getOutcomeStatus());
            String failReason = alloc != null && !alloc.getFailureReason().isBlank()
                    ? alloc.getFailureReason()
                    : (unknown ? "ALLOCATION_SOLVER_UNKNOWN" : "NO_AVAILABLE_TECHNICIAN");
            tx.executeWithoutResult(status -> {
                Instant now = Instant.now();
                int fenced = attemptRepository.transitionWithFence(
                        ctx.operationId(), ctx.claimToken(), "ALLOCATING", "FAILED", failReason, now);
                if (fenced == 1) {
                    bookingRepository.lockById(bookingId).ifPresent(b -> {
                        if ("ALLOCATING".equals(b.getAllocationStatus())
                                && ctx.operationId().equals(b.getActiveAllocationOperationId())) {
                            b.setAllocationStatus("UNALLOCATED");
                            b.setActiveAllocationOperationId(null);
                            b.setUpdatedAt(now);
                            bookingRepository.save(b);
                        }
                    });
                }
            });
            throw new DomainException(unknown
                    ? BookingErrorCode.ALLOCATION_UNKNOWN
                    : BookingErrorCode.NO_AVAILABLE_TECHNICIAN);
        }

        final AllocateTechnicianResponse finalAlloc = alloc;
        BookingResponse response = tx.execute(status -> {
            Instant now = Instant.now();
            BookingEntity booking = bookingRepository.lockById(bookingId)
                    .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
            if (booking.getAssignmentGeneration() != ctx.expectedGen()
                    || !"REQUESTED".equals(booking.getStatus())
                    || !AssignmentStatus.UNFULFILLABLE.name().equalsIgnoreCase(booking.getAssignmentStatus())
                    || !"ALLOCATING".equals(booking.getAllocationStatus())
                    || !ctx.operationId().equals(booking.getActiveAllocationOperationId())) {
                int fenced = attemptRepository.transitionKeepingLease(
                        ctx.operationId(), ctx.claimToken(), "ALLOCATING", "COMPENSATION_PENDING",
                        now.plusSeconds(15), "FREE_RESCHEDULE_STATE_CHANGED", now);
                if (fenced == 1 && "ALLOCATING".equals(booking.getAllocationStatus())) {
                    booking.setAllocationStatus("COMPENSATION_PENDING");
                    booking.setUpdatedAt(now);
                    bookingRepository.save(booking);
                }
                return null;
            }
            int fenced = attemptRepository.transitionWithFence(
                    ctx.operationId(), ctx.claimToken(), "ALLOCATING", "ALLOCATED", null, now);
            if (fenced == 0) {
                throw new DomainException(CommonErrorCode.CONFLICT);
            }
            long resolvedGen = finalAlloc.getAssignmentGeneration() > 0
                    ? finalAlloc.getAssignmentGeneration()
                    : ctx.targetGen();
            String nextAssignStatus = !finalAlloc.getAssignmentStatus().isBlank()
                    ? finalAlloc.getAssignmentStatus()
                    : AssignmentStatus.OFFERED.name();
            boolean committed = AssignmentStatus.COMMITTED.name().equalsIgnoreCase(nextAssignStatus);
            booking.setPreferredStart(request.preferredStart());
            booking.setPreferredEnd(effectiveEnd);
            booking.setDeclinedTechnicianIds(null);
            booking.setReassignmentReason(null);
            booking.setStatus("ASSIGNED");
            booking.setAllocationStatus("ALLOCATED");
            booking.setAssignmentStatus(nextAssignStatus);
            booking.setAssignmentGeneration(resolvedGen);
            booking.setOfferExpiresAt(committed
                    ? null
                    : parseOptionalInstant(finalAlloc.getOfferExpiresAtIso(),
                            AssignmentStatus.OFFERED.name().equals(nextAssignStatus) ? offerExpiry : null));
            booking.setAssignmentCommittedAt(committed ? now : null);
            booking.setActiveAllocationOperationId(ctx.operationId());
            booking.setAssignedTechnicianId(parseUuidOrNull(finalAlloc.getTechnicianId()));
            booking.setAssignedTechnicianProfileId(finalAlloc.getTechnicianProfileId());
            booking.setAssignedTechnicianName(finalAlloc.getTechnicianName());
            booking.setUpdatedAt(now);
            BookingEntity saved = bookingRepository.saveAndFlush(booking);
            sagaRepository.findByBookingId(bookingId).ifPresent(saga -> {
                saga.setSagaStatus("ALLOCATED");
                saga.setCurrentStep("COMPLETED");
                saga.setProviderId(saved.getProviderId());
                saga.setAssignedTechnicianId(saved.getAssignedTechnicianId());
                saga.setFailureReason(null);
                saga.setUpdatedAt(now);
                saga.setCompletedAt(now);
                sagaRepository.save(saga);
            });
            applySwappedAllocationsLocked(finalAlloc.getSwappedAllocationsList(), now);
            recordHistory(bookingId, "REQUESTED", "ASSIGNED", actor.userId(),
                    "Customer used free reschedule to " + request.preferredStart());
            publishDomainEvent(DomainEventContracts.BOOKING_RESCHEDULE_CONFIRMED, saved);
            if (AssignmentStatus.OFFERED.name().equals(nextAssignStatus)) {
                publishDomainEvent(DomainEventContracts.BOOKING_OFFERED, saved);
            }
            return toBookingResponse(saved);
        });
        if (response == null) {
            compensateAllocation(tx, bookingId, ctx.operationId(), ctx.claimToken(),
                    "COMPENSATION_PENDING", "FREE_RESCHEDULE_STATE_CHANGED");
            throw new DomainException(BookingErrorCode.STALE_ASSIGNMENT_GENERATION);
        }
        return response;
    }

    // Never add @Transactional here: DB locks must NOT be held across gRPC calls.
    public void promotePlannedOffer(UUID bookingId, long expectedGeneration) {
        BookingEntity candidate = bookingRepository.findById(bookingId).orElse(null);
        if (candidate == null
                || !"ASSIGNED".equals(candidate.getStatus())
                || !"ALLOCATED".equals(candidate.getAllocationStatus())
                || !AssignmentStatus.PLANNED.name().equalsIgnoreCase(candidate.getAssignmentStatus())
                || candidate.getAssignmentGeneration() != expectedGeneration) {
            return;
        }
        Instant now = Instant.now();
        Instant offerExpiry = computeOfferExpiry(candidate.getPreferredStart(), now);
        AllocateTechnicianResponse promoted = providerGrpcClient.promotePlannedAllocation(
                bookingId, expectedGeneration, offerExpiry);
        if (promoted == null || !promoted.getAllocated()) {
            return;
        }
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(status -> {
            BookingEntity booking = bookingRepository.lockById(bookingId).orElse(null);
            if (booking == null
                    || booking.getAssignmentGeneration() != expectedGeneration
                    || !"ASSIGNED".equals(booking.getStatus())
                    || !"ALLOCATED".equals(booking.getAllocationStatus())
                    || !AssignmentStatus.PLANNED.name().equalsIgnoreCase(booking.getAssignmentStatus())) {
                return;
            }
            Instant finish = Instant.now();
            String nextStatus = !promoted.getAssignmentStatus().isBlank()
                    ? promoted.getAssignmentStatus()
                    : AssignmentStatus.OFFERED.name();
            boolean committed = AssignmentStatus.COMMITTED.name().equalsIgnoreCase(nextStatus);
            booking.setAssignmentStatus(nextStatus);
            booking.setOfferExpiresAt(committed
                    ? null
                    : parseOptionalInstant(promoted.getOfferExpiresAtIso(), offerExpiry));
            if (committed) {
                booking.setAssignmentCommittedAt(finish);
            }
            booking.setUpdatedAt(finish);
            BookingEntity saved = bookingRepository.saveAndFlush(booking);
            recordHistory(bookingId, "ASSIGNED", "ASSIGNED", "SYSTEM_OFFER_DISPATCH",
                    "Promoted PLANNED assignment to " + nextStatus);
            if (AssignmentStatus.OFFERED.name().equals(nextStatus)) {
                publishDomainEvent(DomainEventContracts.BOOKING_OFFERED, saved);
            }
        });
    }

    public record EmergencyLeaveWindow(Instant startsAt, Instant endsAt) {}

    private record EmergencyReassignContext(
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd,
            UUID providerId,
            String serviceAreaCode,
            Set<UUID> excludedTechIds,
            long expectedGen,
            String reason) {}

    private boolean isEmergencyLeavePending(BookingEntity booking) {
        return booking.getAssignedTechnicianId() != null
                && parseExcludedTechIds(booking.getDeclinedTechnicianIds())
                        .contains(booking.getAssignedTechnicianId());
    }

    private void removeExcludedTechId(BookingEntity booking, UUID technicianId) {
        if (technicianId == null || booking.getDeclinedTechnicianIds() == null) {
            return;
        }
        Set<UUID> excluded = parseExcludedTechIds(booking.getDeclinedTechnicianIds());
        if (excluded.remove(technicianId)) {
            booking.setDeclinedTechnicianIds(joinExcludedTechIds(excluded));
        }
    }

    private EmergencyReassignContext beginEmergencyReassignmentLocked(
            BookingEntity booking,
            UUID technicianId,
            String effectiveReason,
            Instant now) {
        Set<UUID> excluded = parseExcludedTechIds(booking.getDeclinedTechnicianIds());
        if (technicianId != null) {
            excluded.add(technicianId);
        }
        booking.setDeclinedTechnicianIds(joinExcludedTechIds(excluded));
        booking.setAssignmentStatus(AssignmentStatus.REASSIGNING.name());
        booking.setAllocationStatus("REASSIGNING");
        booking.setAssignmentGeneration(booking.getAssignmentGeneration() + 1L);
        booking.setReassignmentReason(effectiveReason);
        booking.setOfferExpiresAt(null);
        booking.setAssignmentCommittedAt(null);
        booking.setUpdatedAt(now);
        BookingEntity saved = bookingRepository.saveAndFlush(booking);
        recordHistory(saved.getId(), "ASSIGNED", "ASSIGNED", "SYSTEM_EMERGENCY_LEAVE", effectiveReason);
        publishDomainEvent(DomainEventContracts.BOOKING_REASSIGNING, saved, false,
                Map.of("reason", effectiveReason));
        return new EmergencyReassignContext(
                saved.getServiceId(),
                saved.getDeviceType(),
                saved.getPreferredStart(),
                saved.getPreferredEnd(),
                saved.getProviderId(),
                joinAreaCodes(saved.getProvinceCode(), saved.getWardCode()),
                excluded,
                saved.getAssignmentGeneration(),
                effectiveReason);
    }

    // Never add @Transactional here: DB locks must NOT be held across gRPC calls.
    public void handleTechnicianEmergencyLeave(UUID bookingId, UUID technicianId, String reason) {
        handleTechnicianEmergencyLeave(bookingId, technicianId, reason, List.of(), null);
    }

    // Never add @Transactional here: DB locks must NOT be held across gRPC calls.
    public void handleTechnicianEmergencyLeave(
            UUID bookingId,
            UUID technicianId,
            String reason,
            List<EmergencyLeaveWindow> unavailableWindows,
            Long expectedGeneration) {
        handleTechnicianEmergencyLeave(bookingId, technicianId, reason, unavailableWindows, expectedGeneration, null);
    }

    void handleTechnicianEmergencyLeave(
            UUID bookingId, UUID technicianId, String reason, List<EmergencyLeaveWindow> unavailableWindows,
            Long expectedGeneration, EmergencyLeaveWindow effective) {
        if (bookingId == null || technicianId == null) {
            return;
        }
        String effectiveReason = reason != null && !reason.isBlank()
                ? "KTV nghỉ khẩn cấp: " + reason.trim()
                : "Kỹ thuật viên nghỉ khẩn cấp";
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        EmergencyReassignContext ctx = tx.execute(status -> {
            BookingEntity booking = bookingRepository.lockById(bookingId).orElse(null);
            if (booking == null
                    || !"ASSIGNED".equals(booking.getStatus())
                    || booking.getArrivedAt() != null
                    || !technicianId.equals(booking.getAssignedTechnicianId())) {
                return null;
            }
            if (expectedGeneration != null && expectedGeneration > 0
                    && booking.getAssignmentGeneration() != expectedGeneration) {
                return null;
            }
            // Only Provider knows the allocation's buffers. Older events carry no effective interval.
            Instant start = effective == null ? booking.getPreferredStart() : effective.startsAt();
            Instant end = effective == null ? booking.getPreferredEnd() : effective.endsAt();
            if (unavailableWindows != null && !unavailableWindows.isEmpty() && start != null && end != null) {
                boolean overlaps = unavailableWindows.stream()
                        .anyMatch(w -> w.startsAt() != null && w.endsAt() != null
                                && start.isBefore(w.endsAt()) && end.isAfter(w.startsAt()));
                if (!overlaps) {
                    return null;
                }
            }
            Instant now = Instant.now();
            if ("COMMITTING".equals(booking.getAllocationStatus())
                    || "REASSIGNING".equals(booking.getAllocationStatus())) {
                // Defer to acceptBookingOffer TX2 or AssignmentRecoveryWorker once COMMITTING settles.
                Set<UUID> excluded = parseExcludedTechIds(booking.getDeclinedTechnicianIds());
                excluded.add(technicianId);
                booking.setDeclinedTechnicianIds(joinExcludedTechIds(excluded));
                booking.setReassignmentReason(effectiveReason);
                booking.setUpdatedAt(now);
                bookingRepository.saveAndFlush(booking);
                return null;
            }
            if (!"ALLOCATED".equals(booking.getAllocationStatus())) {
                return null;
            }
            return beginEmergencyReassignmentLocked(booking, technicianId, effectiveReason, now);
        });

        if (ctx != null) {
            executeAutoReassignmentStep(
                    tx, bookingId, ctx.expectedGen(), ctx.serviceId(), ctx.deviceType(),
                    ctx.preferredStart(), ctx.preferredEnd(), ctx.providerId(),
                    ctx.serviceAreaCode(), ctx.excludedTechIds(),
                    effectiveReason, "SYSTEM_EMERGENCY_LEAVE");
        }
    }

    /** Recovery is read/RPC/write: never hold Booking row locks while calling Provider. */
    public void recoverAssignment(UUID bookingId, long expectedGeneration) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        BookingEntity candidate = bookingRepository.findById(bookingId).orElse(null);
        if (candidate == null || !"ASSIGNED".equals(candidate.getStatus())
                || candidate.getAssignmentGeneration() != expectedGeneration) {
            return;
        }
        if (AssignmentStatus.REASSIGNING.name().equals(candidate.getAssignmentStatus())) {
            executeAutoReassignmentStep(tx, bookingId, expectedGeneration, candidate.getServiceId(),
                    candidate.getDeviceType(), candidate.getPreferredStart(), candidate.getPreferredEnd(),
                    candidate.getProviderId(), joinAreaCodes(candidate.getProvinceCode(), candidate.getWardCode()),
                    parseExcludedTechIds(candidate.getDeclinedTechnicianIds()), candidate.getReassignmentReason(), "ASSIGNMENT_RECOVERY");
            return;
        }
        var snapshot = providerGrpcClient.getBookingAllocation(bookingId);
        if (snapshot == null) {
            return;
        }
        if ("COMMITTING".equals(candidate.getAllocationStatus())) {
            boolean emergencyFlagged = isEmergencyLeavePending(candidate);
            boolean committed = snapshot.getFound() && snapshot.getAssignmentGeneration() == expectedGeneration
                    && "COMMITTED".equals(snapshot.getAssignmentStatus())
                    && snapshot.getTechnicianId().equals(String.valueOf(candidate.getAssignedTechnicianId()));
            if (!emergencyFlagged && !committed && snapshot.getFound() && snapshot.getAssignmentGeneration() == expectedGeneration
                    && (candidate.getOfferExpiresAt() == null || Instant.now().isBefore(candidate.getOfferExpiresAt()))) {
                var response = providerGrpcClient.commitBookingAllocation(
                        bookingId, candidate.getAssignedTechnicianId(), expectedGeneration);
                committed = response != null && response.getAllocated();
            }
            boolean confirmedCommit = committed;
            EmergencyReassignContext pendingEmergency = tx.execute(status -> {
                var current = bookingRepository.lockById(bookingId).orElse(null);
                if (current == null || current.getAssignmentGeneration() != expectedGeneration
                        || !"ASSIGNED".equals(current.getStatus()) || !"COMMITTING".equals(current.getAllocationStatus())) {
                    return null;
                }
                Instant now = Instant.now();
                if (isEmergencyLeavePending(current)) {
                    String emgReason = current.getReassignmentReason() != null && !current.getReassignmentReason().isBlank()
                            ? current.getReassignmentReason()
                            : "Kỹ thuật viên nghỉ khẩn cấp";
                    return beginEmergencyReassignmentLocked(current, current.getAssignedTechnicianId(), emgReason, now);
                }
                current.setAllocationStatus("ALLOCATED");
                current.setUpdatedAt(now);
                if (confirmedCommit) {
                    current.setAssignmentStatus(AssignmentStatus.COMMITTED.name());
                    current.setAssignmentCommittedAt(now);
                    current.setOfferExpiresAt(null);
                    bookingRepository.saveAndFlush(current);
                    recordHistory(bookingId, "ASSIGNED", "ASSIGNED", "ASSIGNMENT_RECOVERY", "Recovered committed job offer");
                    publishDomainEvent(DomainEventContracts.BOOKING_OFFER_COMMITTED, current);
                } else {
                    current.setAssignmentStatus(AssignmentStatus.OFFERED.name());
                    current.setOfferExpiresAt(now);
                    bookingRepository.saveAndFlush(current);
                }
                return null;
            });
            if (pendingEmergency != null) {
                executeAutoReassignmentStep(
                        tx, bookingId, pendingEmergency.expectedGen(), pendingEmergency.serviceId(),
                        pendingEmergency.deviceType(), pendingEmergency.preferredStart(),
                        pendingEmergency.preferredEnd(), pendingEmergency.providerId(),
                        pendingEmergency.serviceAreaCode(), pendingEmergency.excludedTechIds(),
                        pendingEmergency.reason(), "SYSTEM_EMERGENCY_LEAVE");
            }
            return;
        }
        if (AssignmentStatus.PLANNED.name().equals(candidate.getAssignmentStatus()) && snapshot.getFound()
                && snapshot.getAssignmentGeneration() > expectedGeneration) {
            tx.executeWithoutResult(status -> {
                var current = bookingRepository.lockById(bookingId).orElse(null);
                if (current == null || current.getAssignmentGeneration() != expectedGeneration
                        || !"ASSIGNED".equals(current.getStatus()) || !"PLANNED".equals(current.getAssignmentStatus())
                        || !"ALLOCATED".equals(current.getAllocationStatus())) {
                    return;
                }
                Instant now = Instant.now();
                String oldProfile = current.getAssignedTechnicianProfileId();
                String nextStatus = !snapshot.getAssignmentStatus().isBlank()
                        ? snapshot.getAssignmentStatus()
                        : AssignmentStatus.PLANNED.name();
                boolean committed = AssignmentStatus.COMMITTED.name().equalsIgnoreCase(nextStatus);
                current.setAssignedTechnicianId(parseUuidOrNull(snapshot.getTechnicianId()));
                current.setAssignedTechnicianProfileId(snapshot.getTechnicianProfileId());
                current.setAssignedTechnicianName(snapshot.getTechnicianName());
                current.setAssignmentStatus(nextStatus);
                current.setAssignmentGeneration(snapshot.getAssignmentGeneration());
                current.setOfferExpiresAt(committed
                        ? null
                        : parseOptionalInstant(snapshot.getOfferExpiresAtIso(), current.getOfferExpiresAt()));
                current.setAssignmentCommittedAt(committed ? now : null);
                current.setUpdatedAt(now);
                BookingEntity saved = bookingRepository.saveAndFlush(current);
                if (oldProfile == null || !oldProfile.equals(saved.getAssignedTechnicianProfileId())) {
                    publishBookingReassignedEvent(saved, oldProfile, "Recovered planned allocation", now);
                }
                if (committed) {
                    publishDomainEvent(DomainEventContracts.BOOKING_OFFER_COMMITTED, saved);
                } else if (AssignmentStatus.OFFERED.name().equals(nextStatus)) {
                    publishDomainEvent(DomainEventContracts.BOOKING_OFFERED, saved);
                }
            });
        }
    }

    private static UUID autoReassignmentOperationId(UUID bookingId, long generation) {
        return UUID.nameUUIDFromBytes(("auto-reassign:" + bookingId + ":" + generation)
                .getBytes(StandardCharsets.UTF_8));
    }

    private void applySwappedAllocationsLocked(
            List<SwappedAllocation> swaps,
            Instant now) {
        if (swaps == null || swaps.isEmpty()) {
            return;
        }
        for (var swap : swaps.stream().sorted(Comparator.comparing(SwappedAllocation::getBookingId)).toList()) {
            UUID swappedBookingId = parseUuidOrNull(swap.getBookingId());
            if (swappedBookingId == null) {
                continue;
            }
            bookingRepository.lockById(swappedBookingId).ifPresent(other -> {
                if (!"ASSIGNED".equals(other.getStatus()) || !"ALLOCATED".equals(other.getAllocationStatus())
                        || !"PLANNED".equals(other.getAssignmentStatus()) || !"PLANNED".equals(swap.getAssignmentStatus())
                        || other.getAssignmentGeneration() + 1L != swap.getAssignmentGeneration()) {
                    return;
                }
                String oldTechProfileId = other.getAssignedTechnicianProfileId();
                other.setAssignedTechnicianId(parseUuidOrNull(swap.getTechnicianId()));
                other.setAssignedTechnicianProfileId(swap.getTechnicianProfileId());
                other.setAssignedTechnicianName(swap.getTechnicianName());
                if (!swap.getAssignmentStatus().isBlank()) {
                    other.setAssignmentStatus(swap.getAssignmentStatus());
                }
                if (swap.getAssignmentGeneration() > 0) {
                    other.setAssignmentGeneration(swap.getAssignmentGeneration());
                }
                other.setOfferExpiresAt(parseOptionalInstant(swap.getOfferExpiresAtIso(), other.getOfferExpiresAt()));
                other.setUpdatedAt(now);
                BookingEntity savedOther = bookingRepository.saveAndFlush(other);
                recordHistory(swappedBookingId, other.getStatus(), other.getStatus(), "AI_DISPATCHER",
                        "Re-planned assignment to optimize technician capacity");
                publishBookingReassignedEvent(savedOther, oldTechProfileId, "Capacity optimization", now);
            });
        }
    }

    private void persistBookingEvidenceAndWarranty(
            UUID bookingId,
            String requesterProfileId,
            UUID providerId,
            List<UUID> issueMediaIds,
            boolean isWarrantyClaim,
            VerifyOfferingResponse offering,
            String finalDeviceType,
            Instant now) {
        if (issueMediaIds != null && !issueMediaIds.isEmpty()) {
            workEvidenceStorage.reserveAndEnqueueAttached(
                    requesterProfileId,
                    providerId,
                    MediaPurpose.PRIVATE_IMAGE.name(),
                    "BOOKING",
                    bookingId,
                    issueMediaIds,
                    now);
        }
        if (!isWarrantyClaim) {
            WarrantySnapshotService snapshotService = warrantySnapshotServiceProvider != null
                    ? warrantySnapshotServiceProvider.getIfAvailable()
                    : null;
            if (snapshotService != null) {
                int committedWorkmanshipDays = offering.getHasCategoryBounds()
                        ? offering.getWorkmanshipDurationDays()
                        : WarrantySnapshotService.defaultWorkmanshipDays(finalDeviceType);
                Integer categoryDefault = offering.getHasCategoryBounds()
                        ? offering.getDefaultWorkmanshipDays()
                        : null;
                String authoritativeCategory = (offering.getCategory() != null && !offering.getCategory().isBlank())
                        ? offering.getCategory().trim()
                        : finalDeviceType;
                snapshotService.recordCommitmentSnapshot(
                        bookingId,
                        null,
                        1,
                        authoritativeCategory,
                        committedWorkmanshipDays,
                        List.of(),
                        "Fixed-price booking commitment",
                        requesterProfileId,
                        categoryDefault,
                        !offering.getHasCategoryBounds());
            }
        }
    }

    private void cleanupRejectedDraftBooking(BookingEntity booking, BookingAllocationSagaEntity saga) {
        UUID bookingId = booking.getId();
        var attempts = attemptRepository.findByBookingIdOrderByCreatedAtDesc(bookingId);
        if (!attempts.isEmpty()) {
            attemptRepository.deleteAll(attempts);
        }
        var history = historyRepository.findByBookingIdOrderByOccurredAtAsc(bookingId);
        if (!history.isEmpty()) {
            historyRepository.deleteAll(history);
        }
        if (saga != null) {
            sagaRepository.delete(saga);
        }
        bookingRepository.delete(booking);
        bookingRepository.flush();
    }

    private Instant computeOfferExpiry(Instant preferredStart, Instant now) {
        long minutes = !preferredStart.isAfter(now.plus(assignmentPolicy.getUrgentThresholdMinutes(), ChronoUnit.MINUTES))
                ? assignmentPolicy.getUrgentOfferResponseTimeoutMinutes()
                : assignmentPolicy.getOfferResponseTimeoutMinutes();
        return now.plus(Math.max(1L, minutes), ChronoUnit.MINUTES);
    }

    private static Instant parseOptionalInstant(String iso, Instant fallback) {
        if (iso == null || iso.isBlank()) {
            return fallback;
        }
        try {
            return Instant.parse(iso.trim());
        } catch (Exception ex) {
            return fallback;
        }
    }

    private static String joinAreaCodes(String provinceCode, String wardCode) {
        List<String> parts = new ArrayList<>(2);
        if (provinceCode != null && !provinceCode.isBlank()) parts.add(provinceCode.trim());
        if (wardCode != null && !wardCode.isBlank()) parts.add(wardCode.trim());
        return parts.isEmpty() ? null : String.join(",", parts);
    }

    private Set<UUID> parseExcludedTechIds(String raw) {
        Set<UUID> ids = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return ids;
        }
        for (String token : raw.split(",")) {
            UUID parsed = parseUuidOrNull(token.trim());
            if (parsed != null) {
                ids.add(parsed);
            }
        }
        return ids;
    }

    private static String joinExcludedTechIds(Set<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return null;
        }
        return ids.stream().map(UUID::toString).collect(Collectors.joining(","));
    }

    static String mapAllocationFailureReason(String failReason, String fallbackMessage) {
        if (failReason == null || failReason.isBlank()) {
            return fallbackMessage;
        }
        return switch (failReason) {
            case "TECHNICIAN_QUALIFICATION_REQUIRED" ->
                    "Kỹ thuật viên được chọn chưa có đủ chứng chỉ chuyên môn bắt buộc.";
            case "SPECIALTY_MISMATCH" ->
                    "Kỹ thuật viên được chọn chưa đúng chuyên môn của dịch vụ.";
            case "NO_AVAILABLE_TECHNICIAN_IN_WARRANTY_ORGANIZATION", "NO_AVAILABLE_TECHNICIAN" ->
                    "Technician has no available schedule window covering the booking time, or does not match the required specialty/provider.";
            case "SERVICE_NOT_AVAILABLE" ->
                    "Service offering or provider is no longer active.";
            default -> fallbackMessage != null ? fallbackMessage : failReason;
        };
    }
}
