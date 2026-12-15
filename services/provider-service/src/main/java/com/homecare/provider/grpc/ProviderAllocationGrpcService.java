package com.homecare.provider.grpc;

import com.homecare.common.error.DomainException;
import com.homecare.provider.dto.ProviderDtos.ServiceOfferingResponse;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.organization.service.OrganizationDomainService;
import com.homecare.provider.service.ProviderDomainService;
import com.homecare.provider.service.ProviderDomainService.AllocationOutcome;
import com.homecare.provider.service.QualificationEligibilityService;
import com.homecare.provider.service.ServiceCategoryService;
import com.homecare.provider.v1.AllocateTechnicianRequest;
import com.homecare.provider.v1.BookingTechnicianAvailabilityRequest;
import com.homecare.provider.v1.BookingTechnicianAvailabilityResponse;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.provider.v1.CheckDeviceCompatibilityRequest;
import com.homecare.provider.v1.CheckDeviceCompatibilityResponse;
import com.homecare.provider.v1.CommitBookingAllocationRequest;
import com.homecare.provider.v1.PreviewOfferingAvailabilityRequest;
import com.homecare.provider.v1.PreviewOfferingAvailabilityResponse;
import com.homecare.provider.v1.GetBookingAllocationRequest;
import com.homecare.provider.v1.GetBookingAllocationResponse;
import com.homecare.provider.v1.GetServiceCategoryRequest;
import com.homecare.provider.v1.GetServiceCategoryResponse;
import com.homecare.provider.v1.IsUserMemberOfProviderRequest;
import com.homecare.provider.v1.IsUserMemberOfProviderResponse;
import com.homecare.provider.v1.ListProviderNotificationRecipientsRequest;
import com.homecare.provider.v1.ListProviderNotificationRecipientsResponse;
import com.homecare.provider.v1.PromotePlannedAllocationRequest;
import com.homecare.provider.v1.ProviderAllocationServiceGrpc;
import com.homecare.provider.v1.ReassignBookingAutoRequest;
import com.homecare.provider.v1.ReassignTechnicianRequest;
import com.homecare.provider.v1.ReleaseBookingRequest;
import com.homecare.provider.v1.ReleaseBookingResponse;
import com.homecare.provider.v1.ResolveOrganizationProviderRequest;
import com.homecare.provider.v1.ResolveOrganizationProviderResponse;
import com.homecare.provider.v1.SwappedAllocation;
import com.homecare.provider.v1.VerifyOfferingRequest;
import com.homecare.provider.v1.VerifyOfferingResponse;
import com.homecare.provider.v1.VerifyOrganizationMembershipRequest;
import com.homecare.provider.v1.VerifyOrganizationMembershipResponse;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import net.devh.boot.grpc.server.service.GrpcService;
import com.homecare.provider.v1.VerifyInstallProviderAffiliationRequest;
import com.homecare.provider.v1.VerifyInstallProviderAffiliationResponse;

@GrpcService
@RequiredArgsConstructor
public class ProviderAllocationGrpcService extends ProviderAllocationServiceGrpc.ProviderAllocationServiceImplBase {

    private final ProviderDomainService domainService;
    private final OrganizationDomainService organizationService;
    private final ServiceCategoryService categoryService;
    private final QualificationEligibilityService qualificationEligibilityService;

    @Override
    public void getServiceCategory(
            GetServiceCategoryRequest request,
            StreamObserver<GetServiceCategoryResponse> responseObserver) {
        var found = categoryService.findByCode(request.getCode());
        if (found.isEmpty()) {
            responseObserver.onNext(GetServiceCategoryResponse.newBuilder()
                    .setFound(false)
                    .setCode(request.getCode())
                    .build());
        } else {
            ServiceCategoryEntity cat = found.get();
            responseObserver.onNext(GetServiceCategoryResponse.newBuilder()
                    .setFound(true)
                    .setCode(cat.getCode())
                    .setName(cat.getName())
                    .setActive(cat.isActive())
                    .setRequiresQualification(cat.isRequiresQualification())
                    .setMinWorkmanshipDays(cat.getMinWorkmanshipDays())
                    .setMaxWorkmanshipDays(cat.getMaxWorkmanshipDays())
                    .setDefaultWorkmanshipDays(cat.getDefaultWorkmanshipDays())
                    .build());
        }
        responseObserver.onCompleted();
    }

    @Override
    public void listBookingTechnicianAvailability(BookingTechnicianAvailabilityRequest request,
            StreamObserver<BookingTechnicianAvailabilityResponse> observer) {
        var result = BookingTechnicianAvailabilityResponse.newBuilder();
        domainService.listBookingTechnicianAvailability(UUID.fromString(request.getBookingId()),
                UUID.fromString(request.getServiceId()), UUID.fromString(request.getProviderId()),
                request.getDeviceType(), parseInstantOrDefault(request.getStartsAtIso(), null),
                parseInstantOrDefault(request.getEndsAtIso(), null), request.getReassign(),
                request.getServiceAreaCode())
                .forEach(candidate -> result.addCandidates(BookingTechnicianAvailabilityResponse.Candidate.newBuilder()
                        .setTechnicianId(candidate.technicianId().toString())
                        .setFullName(candidate.fullName()).addAllSpecialties(candidate.specialties())
                        .setUnavailableReason(candidate.unavailableReason())));
        observer.onNext(result.build());
        observer.onCompleted();
    }

    @Override
    public void verifyOffering(
            VerifyOfferingRequest request,
            StreamObserver<VerifyOfferingResponse> responseObserver) {
        try {
            UUID serviceId = UUID.fromString(request.getServiceId());
            ServiceOfferingResponse offering = domainService.getOffering(serviceId);
            boolean providerActive = domainService.isProviderActive(offering.providerId());
            ServiceCategoryEntity cat = categoryService.findByCode(offering.category()).orElse(null);
            boolean categoryActive = cat != null && cat.isActive();
            var eligibility = cat != null
                    ? qualificationEligibilityService.evaluateCategory(offering.providerId(), cat)
                    : null;
            boolean requiresQual = eligibility != null && eligibility.requiresQualification();
            boolean qualVerified = eligibility != null && eligibility.eligible();
            boolean identityVerified = domainService.isProviderIdentityVerified(offering.providerId());
            boolean warrantyEligible = offering.active() && providerActive && qualVerified;
            VerifyOfferingResponse.Builder builder = VerifyOfferingResponse.newBuilder()
                    .setServiceId(offering.id().toString())
                    .setProviderId(offering.providerId().toString())
                    .setName(offering.name())
                    .setBasePrice(offering.basePrice())
                    .setActive(warrantyEligible && categoryActive)
                    .setCategory(offering.category())
                    .setCategoryName(cat != null ? cat.getName() : "")
                    .setEstimatedDurationMinutes(offering.estimatedDurationMinutes())
                    .setProviderName(offering.providerName())
                    .setRequiresQualification(requiresQual)
                    .setQualificationVerified(qualVerified)
                    .setInspectionFeePolicy(offering.inspectionFeePolicy().name())
                    .setWorkmanshipDurationDays(offering.workmanshipDurationDays())
                    .setProviderIdentityVerified(identityVerified)
                    .setPriceType(offering.priceType().name())
                    .setInspectionFee(offering.inspectionFee() != null ? offering.inspectionFee() : 0L)
                    .setCategoryInactive(!categoryActive)
                    .setWarrantyEligible(warrantyEligible)
                    .setCompatibilityMode(offering.compatibilityMode() != null
                            ? offering.compatibilityMode().name()
                            : "NOT_APPLICABLE");
            if (cat != null) {
                builder.setHasCategoryBounds(true)
                        .setMinWorkmanshipDays(cat.getMinWorkmanshipDays())
                        .setMaxWorkmanshipDays(cat.getMaxWorkmanshipDays())
                        .setDefaultWorkmanshipDays(cat.getDefaultWorkmanshipDays());
            }
            if (!request.getProvinceCode().isBlank() || !request.getWardCode().isBlank()) {
                builder.setCoverageChecked(true)
                        .setCoverageMatched(domainService.isOfferingCoveredAt(
                                offering.id(), request.getProvinceCode(), request.getWardCode()));
            }
            responseObserver.onNext(builder.build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            VerifyOfferingResponse response = VerifyOfferingResponse.newBuilder()
                    .setServiceId(request.getServiceId())
                    .setActive(false)
                    .build();
            responseObserver.onNext(response);
            responseObserver.onCompleted();
        }
    }

    @Override
    public void checkDeviceCompatibility(
            CheckDeviceCompatibilityRequest request,
            StreamObserver<CheckDeviceCompatibilityResponse> responseObserver) {
        try {
            UUID serviceId = UUID.fromString(request.getServiceId());
            var result = domainService.checkOfferingCompatibilityInternal(
                    serviceId,
                    request.getDeviceType(),
                    request.getDeviceBrand(),
                    request.getDeviceModel(),
                    request.getSpecsJson());
            CheckDeviceCompatibilityResponse.Builder builder = CheckDeviceCompatibilityResponse.newBuilder()
                    .setStatus(result.status().name());
            if (result.reasons() != null) {
                builder.addAllReasons(result.reasons());
            }
            if (result.missingSpecKeys() != null) {
                builder.addAllMissingSpecKeys(result.missingSpecKeys());
            }
            responseObserver.onNext(builder.build());
            responseObserver.onCompleted();
        } catch (IllegalArgumentException e) {
            responseObserver.onError(Status.INVALID_ARGUMENT
                    .withDescription("Invalid compatibility request: " + e.getMessage())
                    .asRuntimeException());
        } catch (DomainException e) {
            Status status = e.status().value() == 404 ? Status.NOT_FOUND : Status.INVALID_ARGUMENT;
            responseObserver.onError(status
                    .withDescription(e.getMessage())
                    .asRuntimeException());
        } catch (Exception e) {
            responseObserver.onError(Status.INTERNAL
                    .withDescription("Unable to verify device compatibility.")
                    .withCause(e)
                    .asRuntimeException());
        }
    }

    @Override
    public void previewOfferingAvailability(
            PreviewOfferingAvailabilityRequest request,
            StreamObserver<PreviewOfferingAvailabilityResponse> responseObserver) {
        try {
            UUID serviceId = UUID.fromString(request.getServiceId());
            Instant preferredStart = request.getPreferredStartIso().isBlank()
                    ? null
                    : Instant.parse(request.getPreferredStartIso());
            Instant preferredEnd = request.getPreferredEndIso().isBlank()
                    ? null
                    : Instant.parse(request.getPreferredEndIso());
            var outcome = domainService.previewOfferingAvailability(
                    serviceId,
                    request.getProvinceCode(),
                    request.getWardCode(),
                    preferredStart,
                    preferredEnd,
                    request.getDeviceType(),
                    request.getDeviceBrand(),
                    request.getDeviceModel(),
                    request.getSpecsJson(),
                    request.getHasDevice());
            responseObserver.onNext(PreviewOfferingAvailabilityResponse.newBuilder()
                    .setStatus(outcome.status())
                    .addAllReasonCodes(outcome.reasonCodes())
                    .addAllMessages(outcome.messages())
                    .addAllMissingSpecKeys(outcome.missingSpecKeys())
                    .setEstimatedDurationMinutes(outcome.estimatedDurationMinutes())
                    .setPriceType(outcome.priceType())
                    .setBasePrice(outcome.basePrice())
                    .setInspectionFee(outcome.inspectionFee())
                    .setInspectionFeePolicy(outcome.inspectionFeePolicy())
                    .setCompatibilityStatus(outcome.compatibilityStatus())
                    .setCompatibilityMode(outcome.compatibilityMode())
                    .setFeasibleViaReplan(outcome.feasibleViaReplan())
                    .setOutcomeStatus(outcome.outcomeStatus() != null ? outcome.outcomeStatus() : "")
                    .setBufferPrepMinutes(outcome.bufferPrepMinutes())
                    .setBufferTravelMinutes(outcome.bufferTravelMinutes())
                    .setBufferCleanupMinutes(outcome.bufferCleanupMinutes())
                    .build());
            responseObserver.onCompleted();
        } catch (IllegalArgumentException | DateTimeParseException e) {
            responseObserver.onError(Status.INVALID_ARGUMENT
                    .withDescription("Invalid availability preview request: " + e.getMessage())
                    .asRuntimeException());
        } catch (DomainException e) {
            Status status = e.status().value() == 404 ? Status.NOT_FOUND : Status.INVALID_ARGUMENT;
            responseObserver.onError(status
                    .withDescription(e.getMessage())
                    .asRuntimeException());
        } catch (Exception e) {
            responseObserver.onError(Status.INTERNAL
                    .withDescription("Unable to preview offering availability.")
                    .withCause(e)
                    .asRuntimeException());
        }
    }

    @Override
    public void allocateTechnician(
            AllocateTechnicianRequest request,
            StreamObserver<AllocateTechnicianResponse> responseObserver) {
        Instant start = parseInstantOrDefault(request.getPreferredStartIso(), Instant.now().plus(2, ChronoUnit.HOURS));
        Instant end = parseInstantOrDefault(request.getPreferredEndIso(), start.plus(90, ChronoUnit.MINUTES));
        UUID preferredProviderId = parseUuidOrNull(request.getProviderId());
        Set<UUID> excludedTechIds = request.getExcludedTechnicianIdsList().stream()
                .map(this::parseUuidOrNull)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Instant offerExpiresAt = parseInstantOrDefault(request.getOfferExpiresAtIso(), null);

        AllocationOutcome outcome = domainService.allocateTechnicianForBooking(
                parseUuidOrNull(request.getOperationId()),
                request.getIntentId(),
                UUID.fromString(request.getBookingId()),
                UUID.fromString(request.getServiceId()),
                request.getDeviceType(),
                start,
                end,
                preferredProviderId,
                request.getStrictProviderMatch(),
                request.getTechnicianId().isBlank() ? null : UUID.fromString(request.getTechnicianId()),
                request.getServiceAreaCode(),
                excludedTechIds,
                offerExpiresAt,
                request.getForceCommit(),
                request.getMinAssignmentGeneration());

        responseObserver.onNext(buildAllocationResponse(request.getIntentId(), outcome));
        responseObserver.onCompleted();
    }

    @Override
    public void reassignTechnician(
            ReassignTechnicianRequest request,
            StreamObserver<AllocateTechnicianResponse> responseObserver) {
        AllocationOutcome outcome = domainService.reassignTechnicianForBooking(
                parseUuidOrNull(request.getOperationId()),
                UUID.fromString(request.getBookingId()),
                UUID.fromString(request.getNewTechnicianId()),
                parseUuidOrNull(request.getProviderId()),
                request.getReason(),
                parseUuidOrNull(request.getServiceId()),
                request.getDeviceType(),
                request.getServiceAreaCode(),
                parseInstantOrDefault(request.getOfferExpiresAtIso(), null),
                request.getForceCommit());

        responseObserver.onNext(buildAllocationResponse("", outcome));
        responseObserver.onCompleted();
    }

    @Override
    public void commitBookingAllocation(
            CommitBookingAllocationRequest request,
            StreamObserver<AllocateTechnicianResponse> responseObserver) {
        AllocationOutcome outcome = domainService.commitBookingAllocation(
                UUID.fromString(request.getBookingId()),
                parseUuidOrNull(request.getTechnicianId()),
                request.getExpectedGeneration());
        responseObserver.onNext(buildAllocationResponse("", outcome));
        responseObserver.onCompleted();
    }

    @Override
    public void promotePlannedAllocation(
            PromotePlannedAllocationRequest request,
            StreamObserver<AllocateTechnicianResponse> responseObserver) {
        AllocationOutcome outcome = domainService.promotePlannedAllocation(
                UUID.fromString(request.getBookingId()),
                request.getExpectedGeneration(),
                parseInstantOrDefault(request.getOfferExpiresAtIso(), null));
        responseObserver.onNext(buildAllocationResponse("", outcome));
        responseObserver.onCompleted();
    }

    @Override
    public void reassignBookingAuto(
            ReassignBookingAutoRequest request,
            StreamObserver<AllocateTechnicianResponse> responseObserver) {
        Instant start = parseInstantOrDefault(request.getPreferredStartIso(), Instant.now().plus(2, ChronoUnit.HOURS));
        Instant end = parseInstantOrDefault(request.getPreferredEndIso(), start.plus(60, ChronoUnit.MINUTES));
        Set<UUID> excluded = request.getExcludedTechnicianIdsList().stream()
                .map(this::parseUuidOrNull)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        AllocationOutcome outcome = domainService.reassignBookingAuto(
                UUID.fromString(request.getBookingId()),
                UUID.fromString(request.getServiceId()),
                request.getDeviceType(),
                start,
                end,
                parseUuidOrNull(request.getProviderId()),
                request.getServiceAreaCode(),
                excluded,
                request.getReason(),
                parseInstantOrDefault(request.getOfferExpiresAtIso(), null), request.getTargetGeneration());
        responseObserver.onNext(buildAllocationResponse("", outcome));
        responseObserver.onCompleted();
    }

    private AllocateTechnicianResponse buildAllocationResponse(String intentId, AllocationOutcome outcome) {
        AllocateTechnicianResponse.Builder builder = AllocateTechnicianResponse.newBuilder()
                .setIntentId(intentId != null ? intentId : "")
                .setAllocated(outcome.allocated())
                .setFailureReason(outcome.failureReason() == null ? "" : outcome.failureReason())
                .setOutcomeStatus(outcome.outcomeStatus() == null ? "" : outcome.outcomeStatus())
                .setAssignmentStatus(outcome.assignmentStatus() == null ? "" : outcome.assignmentStatus())
                .setAssignmentGeneration(outcome.assignmentGeneration())
                .setOfferExpiresAtIso(outcome.offerExpiresAt() == null ? "" : outcome.offerExpiresAt().toString());
        if (outcome.technicianId() != null) builder.setTechnicianId(outcome.technicianId().toString());
        if (outcome.technicianProfileId() != null) builder.setTechnicianProfileId(outcome.technicianProfileId());
        if (outcome.technicianName() != null) builder.setTechnicianName(outcome.technicianName());
        if (outcome.providerId() != null) builder.setProviderId(outcome.providerId().toString());
        if (outcome.allocationId() != null) builder.setAllocationId(outcome.allocationId().toString());
        if (outcome.swappedAllocations() != null) {
            for (var s : outcome.swappedAllocations()) {
                SwappedAllocation.Builder sb = SwappedAllocation.newBuilder()
                        .setBookingId(s.bookingId().toString())
                        .setTechnicianId(s.technicianId().toString())
                        .setTechnicianProfileId(s.technicianProfileId() != null ? s.technicianProfileId() : "")
                        .setTechnicianName(s.technicianName() != null ? s.technicianName() : "")
                        .setAssignmentStatus(s.assignmentStatus() != null ? s.assignmentStatus() : "OFFERED")
                        .setAssignmentGeneration(s.assignmentGeneration())
                        .setOfferExpiresAtIso(s.offerExpiresAt() != null ? s.offerExpiresAt().toString() : "");
                if (s.allocationId() != null) sb.setAllocationId(s.allocationId().toString());
                builder.addSwappedAllocations(sb.build());
            }
        }
        return builder.build();
    }

    @Override
    public void getBookingAllocation(
            GetBookingAllocationRequest request,
            StreamObserver<GetBookingAllocationResponse> responseObserver) {
        var snap = domainService.getBookingAllocation(UUID.fromString(request.getBookingId()));
        GetBookingAllocationResponse.Builder builder = GetBookingAllocationResponse.newBuilder()
                .setFound(snap.found())
                .setBookingId(snap.bookingId().toString())
                .setTechnicianProfileId(snap.technicianProfileId() == null ? "" : snap.technicianProfileId())
                .setTechnicianName(snap.technicianName() == null ? "" : snap.technicianName())
                .setStatus(snap.status() == null ? "" : snap.status());
        builder.setAssignmentStatus(snap.assignmentStatus() == null ? "" : snap.assignmentStatus())
                .setAssignmentGeneration(snap.assignmentGeneration())
                .setOfferExpiresAtIso(snap.offerExpiresAt() == null ? "" : snap.offerExpiresAt().toString());
        if (snap.technicianId() != null) builder.setTechnicianId(snap.technicianId().toString());
        if (snap.providerId() != null) builder.setProviderId(snap.providerId().toString());
        if (snap.allocationId() != null) builder.setAllocationId(snap.allocationId().toString());
        if (snap.operationId() != null) builder.setOperationId(snap.operationId().toString());
        responseObserver.onNext(builder.build());
        responseObserver.onCompleted();
    }

    @Override
    public void releaseBooking(
            ReleaseBookingRequest request,
            StreamObserver<ReleaseBookingResponse> responseObserver) {
        UUID bookingId = UUID.fromString(request.getBookingId());
        UUID operationId = parseUuidOrNull(request.getOperationId());
        var outcome = request.getMaxAssignmentGeneration() > 0
                ? domainService.releaseBookingThroughGeneration(bookingId, request.getMaxAssignmentGeneration())
                : domainService.releaseBookingByOperation(bookingId, operationId, request.getReason());
        responseObserver.onNext(ReleaseBookingResponse.newBuilder()
                .setReleased(outcome.released())
                .setStatus(outcome.status())
                .build());
        responseObserver.onCompleted();
    }

    @Override
    public void verifyOrganizationMembership(
            VerifyOrganizationMembershipRequest request,
            StreamObserver<VerifyOrganizationMembershipResponse> responseObserver) {
        UUID orgId = parseUuidOrNull(request.getOrganizationId());
        var role = domainService.resolveMembershipRole(orgId, request.getUserId());
        VerifyOrganizationMembershipResponse response = VerifyOrganizationMembershipResponse.newBuilder()
                .setValid(role.isPresent())
                .setRole(role.orElse(""))
                .build();
        responseObserver.onNext(response);
        responseObserver.onCompleted();
    }

    @Override
    public void isUserMemberOfProvider(
            IsUserMemberOfProviderRequest request,
            StreamObserver<IsUserMemberOfProviderResponse> responseObserver) {
        UUID providerId = parseUuidOrNull(request.getProviderId());
        UUID orgId = providerId != null
                ? organizationService.findOrganizationIdIfUserIsMemberOfProvider(providerId, request.getUserId())
                : null;
        responseObserver.onNext(IsUserMemberOfProviderResponse.newBuilder()
                .setMember(orgId != null)
                .setOrganizationId(orgId != null ? orgId.toString() : "")
                .build());
        responseObserver.onCompleted();
    }

    @Override
    public void verifyInstallProviderAffiliation(
            VerifyInstallProviderAffiliationRequest request,
            StreamObserver<VerifyInstallProviderAffiliationResponse> responseObserver) {
        UUID merchantOrgId = parseUuidOrNull(request.getMerchantOrgId());
        UUID installProviderId = parseUuidOrNull(request.getInstallProviderId());
        var serviceOrgId = organizationService.verifyInstallAffiliation(merchantOrgId, installProviderId);
        responseObserver.onNext(VerifyInstallProviderAffiliationResponse.newBuilder()
                .setAffiliated(serviceOrgId.isPresent())
                .setServiceOrgId(serviceOrgId.map(UUID::toString).orElse(""))
                .build());
        responseObserver.onCompleted();
    }

    @Override
    public void listProviderNotificationRecipients(
            ListProviderNotificationRecipientsRequest request,
            StreamObserver<ListProviderNotificationRecipientsResponse> responseObserver) {
        UUID providerId = parseUuidOrNull(request.getProviderId());
        List<String> profileIds = providerId != null
                ? organizationService.listActiveStaffProfileIdsForProvider(providerId)
                : List.of();
        responseObserver.onNext(ListProviderNotificationRecipientsResponse.newBuilder()
                .addAllProfileIds(profileIds)
                .build());
        responseObserver.onCompleted();
    }

    @Override
    public void resolveOrganizationProvider(
            ResolveOrganizationProviderRequest request,
            StreamObserver<ResolveOrganizationProviderResponse> responseObserver) {
        UUID orgId = parseUuidOrNull(request.getOrganizationId());
        var providerId = orgId != null
                ? domainService.findProviderIdByOrganizationId(orgId)
                : Optional.<UUID>empty();
        responseObserver.onNext(ResolveOrganizationProviderResponse.newBuilder()
                .setFound(providerId.isPresent())
                .setProviderId(providerId.map(UUID::toString).orElse(""))
                .build());
        responseObserver.onCompleted();
    }

    private Instant parseInstantOrDefault(String iso, Instant fallback) {
        if (iso == null || iso.isBlank()) {
            return fallback;
        }
        try {
            return Instant.parse(iso);
        } catch (Exception e) {
            return fallback;
        }
    }

    private UUID parseUuidOrNull(String val) {
        if (val == null || val.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(val.trim());
        } catch (Exception e) {
            return null;
        }
    }
}
