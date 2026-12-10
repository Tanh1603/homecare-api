package com.homecare.booking.client;

import com.homecare.common.config.HomecareSecurityProperties;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.OrganizationMembershipVerifier;
import com.homecare.common.security.VerifiedMembership;
import com.homecare.grpc.interceptor.WorkloadAuthClientInterceptor;
import com.homecare.provider.v1.AllocateTechnicianRequest;
import com.homecare.provider.v1.BookingTechnicianAvailabilityRequest;
import com.homecare.provider.v1.BookingTechnicianAvailabilityResponse;
import com.homecare.provider.v1.CheckDeviceCompatibilityRequest;
import com.homecare.provider.v1.CommitBookingAllocationRequest;
import com.homecare.provider.v1.PreviewOfferingAvailabilityRequest;
import com.homecare.provider.v1.PreviewOfferingAvailabilityResponse;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.provider.v1.GetBookingAllocationRequest;
import com.homecare.provider.v1.GetBookingAllocationResponse;
import com.homecare.provider.v1.GetServiceCategoryRequest;
import com.homecare.provider.v1.GetServiceCategoryResponse;
import com.homecare.provider.v1.IsUserMemberOfProviderRequest;
import com.homecare.provider.v1.IsUserMemberOfProviderResponse;
import com.homecare.provider.v1.ListProviderNotificationRecipientsRequest;
import com.homecare.provider.v1.PromotePlannedAllocationRequest;
import com.homecare.provider.v1.ProviderAllocationServiceGrpc;
import com.homecare.provider.v1.ReassignBookingAutoRequest;
import com.homecare.provider.v1.ReassignTechnicianRequest;
import com.homecare.provider.v1.ReleaseBookingRequest;
import com.homecare.provider.v1.ReleaseBookingResponse;
import com.homecare.provider.v1.VerifyOfferingRequest;
import com.homecare.provider.v1.VerifyOfferingResponse;
import com.homecare.provider.v1.VerifyOrganizationMembershipRequest;
import com.homecare.provider.v1.VerifyOrganizationMembershipResponse;
import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.UUID;
import net.devh.boot.grpc.client.inject.GrpcClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class ProviderGrpcClientAdapter implements OrganizationMembershipVerifier {

    private static final Logger log = LoggerFactory.getLogger(ProviderGrpcClientAdapter.class);
    private static final Metadata.Key<String> WORKLOAD_TOKEN_KEY =
            WorkloadAuthClientInterceptor.WORKLOAD_TOKEN_KEY;

    public record AllocationRequestHints(String serviceAreaCode, Instant offerExpiresAt, long minAssignmentGeneration) {
        public AllocationRequestHints(String serviceAreaCode, Instant offerExpiresAt) {
            this(serviceAreaCode, offerExpiresAt, 0L);
        }
    }

    private static final ThreadLocal<AllocationRequestHints> ALLOCATION_HINTS = new ThreadLocal<>();

    public static void setAllocationHints(String serviceAreaCode, Instant offerExpiresAt) {
        setAllocationHints(serviceAreaCode, offerExpiresAt, 0L);
    }

    public static void setAllocationHints(
            String serviceAreaCode,
            Instant offerExpiresAt,
            long minAssignmentGeneration) {
        ALLOCATION_HINTS.set(new AllocationRequestHints(serviceAreaCode, offerExpiresAt, minAssignmentGeneration));
    }

    public static void clearAllocationHints() {
        ALLOCATION_HINTS.remove();
    }

    @GrpcClient("providerService")
    private ProviderAllocationServiceGrpc.ProviderAllocationServiceBlockingStub providerStub;

    private final String workloadToken;

    public ProviderGrpcClientAdapter(HomecareSecurityProperties securityProperties) {
        this.workloadToken = securityProperties.getInternal().getWorkloadToken();
    }

    public BookingTechnicianAvailabilityResponse listBookingTechnicianAvailability(
            BookingTechnicianAvailabilityRequest request) {
        return withInternalMetadata(providerStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .listBookingTechnicianAvailability(request);
    }

    public VerifyOfferingResponse verifyOffering(UUID serviceId) {
        return verifyOffering(serviceId, null, null);
    }

    public VerifyOfferingResponse verifyOffering(UUID serviceId, String provinceCode, String wardCode) {
        VerifyOfferingRequest.Builder builder = VerifyOfferingRequest.newBuilder()
                .setServiceId(serviceId.toString());
        if (provinceCode != null && !provinceCode.isBlank()) {
            builder.setProvinceCode(provinceCode.trim());
        }
        if (wardCode != null && !wardCode.isBlank()) {
            builder.setWardCode(wardCode.trim());
        }
        return withInternalMetadata(providerStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .verifyOffering(builder.build());
    }

    public record CompatibilityCheckResult(
            String status,
            List<String> reasons,
            List<String> missingSpecKeys) {
    }

    public CompatibilityCheckResult checkDeviceCompatibility(
            UUID serviceId,
            String deviceType,
            String brand,
            String model,
            String specsJson) {
        if (serviceId == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "serviceId is required.");
        }
        var response = withInternalMetadata(providerStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .checkDeviceCompatibility(CheckDeviceCompatibilityRequest.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setDeviceType(deviceType != null ? deviceType : "")
                        .setDeviceBrand(brand != null ? brand : "")
                        .setDeviceModel(model != null ? model : "")
                        .setSpecsJson(specsJson != null ? specsJson : "")
                        .build());
        return new CompatibilityCheckResult(
                response.getStatus(),
                response.getReasonsList(),
                response.getMissingSpecKeysList());
    }

    public record AvailabilityPreviewResult(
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
        public AvailabilityPreviewResult(
                String status, List<String> reasonCodes, List<String> messages, List<String> missingSpecKeys,
                int estimatedDurationMinutes, String priceType, long basePrice, long inspectionFee,
                String inspectionFeePolicy, String compatibilityStatus, String compatibilityMode) {
            this(status, reasonCodes, messages, missingSpecKeys, estimatedDurationMinutes, priceType,
                    basePrice, inspectionFee, inspectionFeePolicy, compatibilityStatus, compatibilityMode,
                    false, "AVAILABLE".equals(status) ? "FEASIBLE" : "INFEASIBLE", 10, 15, 5);
        }
    }

    public AvailabilityPreviewResult previewOfferingAvailability(
            UUID serviceId,
            String provinceCode,
            String wardCode,
            Instant preferredStart,
            Instant preferredEnd,
            String deviceType,
            String deviceBrand,
            String deviceModel,
            String specsJson,
            boolean hasDevice) {
        if (serviceId == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "serviceId is required.");
        }
        PreviewOfferingAvailabilityResponse response = withInternalMetadata(providerStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .previewOfferingAvailability(PreviewOfferingAvailabilityRequest.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setProvinceCode(provinceCode != null ? provinceCode : "")
                        .setWardCode(wardCode != null ? wardCode : "")
                        .setPreferredStartIso(preferredStart != null ? preferredStart.toString() : "")
                        .setPreferredEndIso(preferredEnd != null ? preferredEnd.toString() : "")
                        .setDeviceType(deviceType != null ? deviceType : "")
                        .setDeviceBrand(deviceBrand != null ? deviceBrand : "")
                        .setDeviceModel(deviceModel != null ? deviceModel : "")
                        .setSpecsJson(specsJson != null ? specsJson : "")
                        .setHasDevice(hasDevice)
                        .build());
        return new AvailabilityPreviewResult(
                response.getStatus(),
                response.getReasonCodesList(),
                response.getMessagesList(),
                response.getMissingSpecKeysList(),
                response.getEstimatedDurationMinutes(),
                response.getPriceType(),
                response.getBasePrice(),
                response.getInspectionFee(),
                response.getInspectionFeePolicy(),
                response.getCompatibilityStatus(),
                response.getCompatibilityMode(),
                response.getFeasibleViaReplan(),
                response.getOutcomeStatus().isBlank()
                        ? ("AVAILABLE".equals(response.getStatus()) ? "FEASIBLE" : "INFEASIBLE")
                        : response.getOutcomeStatus(),
                response.getBufferPrepMinutes(),
                response.getBufferTravelMinutes(),
                response.getBufferCleanupMinutes());
    }

    public GetServiceCategoryResponse getServiceCategory(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return withInternalMetadata(providerStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .getServiceCategory(GetServiceCategoryRequest.newBuilder()
                        .setCode(code.trim())
                        .build());
    }

    public AllocateTechnicianResponse allocateTechnician(
            String intentId,
            UUID bookingId,
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd) {
        return allocateTechnician(
                intentId, bookingId, serviceId, deviceType, preferredStart, preferredEnd, null, false);
    }

    public AllocateTechnicianResponse allocateTechnician(
            String intentId,
            UUID bookingId,
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd,
            UUID providerId,
            boolean strictProviderMatch) {
        return allocateTechnician(null, intentId, bookingId, serviceId, deviceType,
                preferredStart, preferredEnd, providerId, strictProviderMatch);
    }

    public AllocateTechnicianResponse allocateTechnician(
            UUID operationId,
            String intentId,
            UUID bookingId,
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd,
            UUID providerId,
            boolean strictProviderMatch) {
        AllocationRequestHints hints = ALLOCATION_HINTS.get();
        ALLOCATION_HINTS.remove();
        return allocateTechnician(operationId, intentId, bookingId, serviceId, deviceType,
                preferredStart, preferredEnd, providerId, strictProviderMatch,
                hints != null ? hints.serviceAreaCode() : null,
                java.util.Set.of(),
                hints != null ? hints.offerExpiresAt() : null,
                false,
                hints != null ? hints.minAssignmentGeneration() : 0L);
    }

    public AllocateTechnicianResponse allocateTechnician(
            UUID operationId,
            String intentId,
            UUID bookingId,
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd,
            UUID providerId,
            boolean strictProviderMatch,
            String serviceAreaCode,
            java.util.Set<UUID> excludedTechnicianIds,
            Instant offerExpiresAt,
            boolean forceCommit) {
        return allocateTechnician(
                operationId, intentId, bookingId, serviceId, deviceType,
                preferredStart, preferredEnd, providerId, strictProviderMatch,
                serviceAreaCode, excludedTechnicianIds, offerExpiresAt, forceCommit, 0L);
    }

    public AllocateTechnicianResponse allocateTechnician(
            UUID operationId,
            String intentId,
            UUID bookingId,
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd,
            UUID providerId,
            boolean strictProviderMatch,
            String serviceAreaCode,
            java.util.Set<UUID> excludedTechnicianIds,
            Instant offerExpiresAt,
            boolean forceCommit,
            long minAssignmentGeneration) {
        AllocateTechnicianRequest.Builder builder = AllocateTechnicianRequest.newBuilder()
                .setIntentId(intentId)
                .setBookingId(bookingId.toString())
                .setServiceId(serviceId.toString())
                .setDeviceType(deviceType == null ? "" : deviceType)
                .setPreferredStartIso(preferredStart.toString())
                .setPreferredEndIso(preferredEnd.toString())
                .setStrictProviderMatch(strictProviderMatch)
                .setForceCommit(forceCommit)
                .setMinAssignmentGeneration(minAssignmentGeneration);
        if (operationId != null) {
            builder.setOperationId(operationId.toString());
        }
        if (providerId != null) {
            builder.setProviderId(providerId.toString());
        }
        if (serviceAreaCode != null && !serviceAreaCode.isBlank()) {
            builder.setServiceAreaCode(serviceAreaCode);
        }
        if (excludedTechnicianIds != null) {
            excludedTechnicianIds.forEach(id -> builder.addExcludedTechnicianIds(id.toString()));
        }
        if (offerExpiresAt != null) {
            builder.setOfferExpiresAtIso(offerExpiresAt.toString());
        }
        return withInternalMetadata(providerStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .allocateTechnician(builder.build());
    }

    public AllocateTechnicianResponse commitBookingAllocation(
            UUID bookingId,
            UUID technicianId,
            long expectedGeneration) {
        CommitBookingAllocationRequest.Builder builder = CommitBookingAllocationRequest.newBuilder()
                .setBookingId(bookingId.toString())
                .setExpectedGeneration(expectedGeneration);
        if (technicianId != null) {
            builder.setTechnicianId(technicianId.toString());
        }
        return withInternalMetadata(providerStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .commitBookingAllocation(builder.build());
    }

    public AllocateTechnicianResponse promotePlannedAllocation(
            UUID bookingId,
            long expectedGeneration,
            Instant offerExpiresAt) {
        PromotePlannedAllocationRequest.Builder builder = PromotePlannedAllocationRequest.newBuilder()
                .setBookingId(bookingId.toString())
                .setExpectedGeneration(expectedGeneration);
        if (offerExpiresAt != null) {
            builder.setOfferExpiresAtIso(offerExpiresAt.toString());
        }
        return withInternalMetadata(providerStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .promotePlannedAllocation(builder.build());
    }

    public AllocateTechnicianResponse reassignBookingAuto(
            UUID bookingId,
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd,
            UUID providerId,
            String serviceAreaCode,
            java.util.Set<UUID> excludedTechnicianIds,
            String reason,
            Instant offerExpiresAt,
            long targetGeneration) {
        ReassignBookingAutoRequest.Builder builder = ReassignBookingAutoRequest.newBuilder()
                .setBookingId(bookingId.toString())
                .setServiceId(serviceId.toString())
                .setDeviceType(deviceType != null ? deviceType : "")
                .setPreferredStartIso(preferredStart.toString())
                .setPreferredEndIso(preferredEnd.toString())
                .setReason(reason != null ? reason : "");
        builder.setTargetGeneration(targetGeneration);
        if (providerId != null) {
            builder.setProviderId(providerId.toString());
        }
        if (serviceAreaCode != null && !serviceAreaCode.isBlank()) {
            builder.setServiceAreaCode(serviceAreaCode);
        }
        if (excludedTechnicianIds != null) {
            excludedTechnicianIds.forEach(id -> builder.addExcludedTechnicianIds(id.toString()));
        }
        if (offerExpiresAt != null) {
            builder.setOfferExpiresAtIso(offerExpiresAt.toString());
        }
        return withInternalMetadata(providerStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .reassignBookingAuto(builder.build());
    }

    @Override
    public VerifiedMembership verify(UUID organizationId, String userId) {
        if (organizationId == null || userId == null || userId.isBlank()) {
            return VerifiedMembership.of(organizationId, userId, null, false);
        }
        try {
            VerifyOrganizationMembershipResponse response = withInternalMetadata(providerStub)
                    .withDeadlineAfter(3, TimeUnit.SECONDS)
                    .verifyOrganizationMembership(VerifyOrganizationMembershipRequest.newBuilder()
                            .setOrganizationId(organizationId.toString())
                            .setUserId(userId)
                            .build());
            return VerifiedMembership.of(organizationId, userId, response.getRole(), response.getValid());
        } catch (StatusRuntimeException e) {
            throw new DomainException(CommonErrorCode.MEMBERSHIP_UNAVAILABLE);
        } catch (Exception e) {
            log.warn("Provider org membership gRPC verification failed for org {} user {}: {}",
                    organizationId, userId, e.getMessage());
            return VerifiedMembership.of(organizationId, userId, null, false);
        }
    }

    public AllocateTechnicianResponse assignTechnician(UUID bookingId, UUID serviceId, String deviceType,
            Instant start, Instant end, UUID providerId, UUID technicianId) {
        return assignTechnician(UUID.randomUUID(), bookingId, serviceId, deviceType, start, end, providerId, technicianId);
    }

    public AllocateTechnicianResponse assignTechnician(UUID operationId, UUID bookingId, UUID serviceId, String deviceType,
            Instant start, Instant end, UUID providerId, UUID technicianId) {
        return assignTechnician(operationId, bookingId, serviceId, deviceType, start, end, providerId, technicianId, false);
    }

    public AllocateTechnicianResponse assignTechnician(UUID operationId, UUID bookingId, UUID serviceId, String deviceType,
            Instant start, Instant end, UUID providerId, UUID technicianId, boolean forceCommit) {
        AllocateTechnicianRequest.Builder builder = AllocateTechnicianRequest.newBuilder()
                .setOperationId(operationId.toString())
                .setIntentId("op-" + operationId)
                .setBookingId(bookingId.toString()).setServiceId(serviceId.toString())
                .setDeviceType(deviceType == null ? "" : deviceType)
                .setPreferredStartIso(start.toString()).setPreferredEndIso(end.toString())
                .setStrictProviderMatch(providerId != null).setTechnicianId(technicianId.toString())
                .setForceCommit(forceCommit);
        if (providerId != null) {
            builder.setProviderId(providerId.toString());
        }
        return withInternalMetadata(providerStub).withDeadlineAfter(3, TimeUnit.SECONDS)
                .allocateTechnician(builder.build());
    }

    public ReleaseBookingResponse releaseBooking(UUID bookingId, UUID operationId, String reason) {
        return releaseBooking(bookingId, operationId, reason, 0L);
    }

    public ReleaseBookingResponse releaseBooking(UUID bookingId, UUID operationId, String reason, long maxGeneration) {
        ReleaseBookingRequest.Builder builder = ReleaseBookingRequest.newBuilder()
                .setBookingId(bookingId.toString())
                .setMaxAssignmentGeneration(maxGeneration)
                .setReason(reason == null ? "" : reason);
        if (operationId != null) {
            builder.setOperationId(operationId.toString());
        }
        return withInternalMetadata(providerStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .releaseBooking(builder.build());
    }

    public AllocateTechnicianResponse reassignTechnician(
            UUID operationId,
            UUID bookingId,
            UUID newTechnicianId,
            UUID providerId,
            String reason) {
        return reassignTechnician(operationId, bookingId, newTechnicianId, providerId, reason, null, null);
    }

    public AllocateTechnicianResponse reassignTechnician(
            UUID operationId,
            UUID bookingId,
            UUID newTechnicianId,
            UUID providerId,
            String reason,
            UUID serviceId,
            String deviceType) {
        return reassignTechnician(operationId, bookingId, newTechnicianId, providerId, reason, serviceId, deviceType, false);
    }

    public AllocateTechnicianResponse reassignTechnician(
            UUID operationId,
            UUID bookingId,
            UUID newTechnicianId,
            UUID providerId,
            String reason,
            UUID serviceId,
            String deviceType,
            boolean forceCommit) {
        ReassignTechnicianRequest.Builder builder = ReassignTechnicianRequest.newBuilder()
                .setBookingId(bookingId.toString())
                .setNewTechnicianId(newTechnicianId.toString())
                .setReason(reason == null ? "" : reason)
                .setForceCommit(forceCommit);
        if (operationId != null) {
            builder.setOperationId(operationId.toString());
        }
        if (providerId != null) {
            builder.setProviderId(providerId.toString());
        }
        if (serviceId != null) {
            builder.setServiceId(serviceId.toString());
        }
        if (deviceType != null && !deviceType.isBlank()) {
            builder.setDeviceType(deviceType);
        }
        AllocationRequestHints hints = ALLOCATION_HINTS.get();
        ALLOCATION_HINTS.remove();
        if (hints != null) {
            if (hints.serviceAreaCode() != null && !hints.serviceAreaCode().isBlank()) {
                builder.setServiceAreaCode(hints.serviceAreaCode());
            }
            if (hints.offerExpiresAt() != null) {
                builder.setOfferExpiresAtIso(hints.offerExpiresAt().toString());
            }
        }
        return withInternalMetadata(providerStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .reassignTechnician(builder.build());
    }

    public GetBookingAllocationResponse getBookingAllocation(UUID bookingId) {
        return withInternalMetadata(providerStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .getBookingAllocation(GetBookingAllocationRequest.newBuilder()
                        .setBookingId(bookingId.toString())
                        .build());
    }

    public boolean isUserMemberOfProvider(UUID providerId, String userId) {
        if (providerId == null || userId == null || userId.isBlank()) {
            return false;
        }
        IsUserMemberOfProviderResponse resp = withInternalMetadata(providerStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .isUserMemberOfProvider(IsUserMemberOfProviderRequest.newBuilder()
                        .setProviderId(providerId.toString())
                        .setUserId(userId)
                        .build());
        return resp.getMember();
    }

    public List<String> listProviderNotificationRecipients(UUID providerId) {
        if (providerId == null) {
            return List.of();
        }
        var response = withInternalMetadata(providerStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .listProviderNotificationRecipients(
                        ListProviderNotificationRecipientsRequest.newBuilder()
                                .setProviderId(providerId.toString())
                                .build());
        return response.getProfileIdsList();
    }

    private ProviderAllocationServiceGrpc.ProviderAllocationServiceBlockingStub withInternalMetadata(
            ProviderAllocationServiceGrpc.ProviderAllocationServiceBlockingStub stub) {
        Metadata metadata = new Metadata();
        metadata.put(WORKLOAD_TOKEN_KEY, workloadToken);
        return stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata));
    }
}
