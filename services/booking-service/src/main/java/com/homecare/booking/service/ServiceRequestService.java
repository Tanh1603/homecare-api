package com.homecare.booking.service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.HouseholdVerificationClient.ResolvedServiceAddress;
import com.homecare.booking.client.HouseholdVerificationClient.VerifiedDeviceDetails;
import com.homecare.booking.client.HouseholdVerificationClient.WarrantyCheckStatus;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.config.BookingPolicyProperties;
import com.homecare.booking.dto.BookingDtos.IssueMediaUrlResponse;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.BookingOutboxEventEntity;
import com.homecare.booking.entity.BookingPaymentEntity;
import com.homecare.booking.entity.BookingPurpose;
import com.homecare.booking.entity.InspectionFeePolicy;
import com.homecare.booking.entity.QuotationEntity;
import com.homecare.booking.entity.ServiceRequestEntity;
import com.homecare.booking.exception.BookingErrorCode;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.booking.repository.BookingPaymentRepository;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.booking.repository.QuotationRepository;
import com.homecare.booking.repository.ServiceRequestRepository;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.common.web.PageResponse;
import com.homecare.provider.v1.VerifyOfferingResponse;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.RequiredArgsConstructor;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class ServiceRequestService {

    public static final int MAX_FALLBACK_ROUNDS = 3;

    private final BookingPolicyProperties policyProperties;
    private final ServiceRequestRepository requestRepository;
    private final QuotationRepository quotationRepository;
    private final BookingRepository bookingRepository;
    private final BookingPaymentRepository bookingPaymentRepository;
    private final BookingOutboxEventRepository outboxRepository;
    private final HouseholdVerificationClient householdClient;
    private final ObjectProvider<ProviderGrpcClientAdapter> providerGrpcClientProvider;
    private final ObjectProvider<BookingLifecycleService> bookingLifecycleServiceProvider;
    private final WorkEvidenceStoragePort workEvidenceStorage;
    private final ObjectMapper objectMapper;

    public record CreateServiceRequestInput(
            @NotBlank String requestType,
            @NotBlank String serviceCategory,
            UUID serviceOfferingId,
            String priceType,
            Boolean requiresOnsiteSurvey,
            @PositiveOrZero Long inspectionFee,
            UUID deviceId,
            UUID orderLineId,
            UUID warrantyId,
            UUID preferredProviderId,
            UUID serviceAddressId,
            String address,
            String issueDescription,
            Instant preferredStart,
            Instant preferredEnd,
            String inspectionFeePolicy,
            List<UUID> issueMediaIds) {

        public CreateServiceRequestInput(
                String requestType,
                String serviceCategory,
                UUID serviceOfferingId,
                String priceType,
                Boolean requiresOnsiteSurvey,
                Long inspectionFee,
                UUID deviceId,
                UUID orderLineId,
                UUID warrantyId,
                UUID preferredProviderId,
                UUID serviceAddressId,
                String address,
                String issueDescription,
                Instant preferredStart,
                Instant preferredEnd,
                String inspectionFeePolicy) {
            this(requestType, serviceCategory, serviceOfferingId, priceType, requiresOnsiteSurvey,
                    inspectionFee, deviceId, orderLineId, warrantyId, preferredProviderId,
                    serviceAddressId, address, issueDescription, preferredStart, preferredEnd,
                    inspectionFeePolicy, List.of());
        }

        public CreateServiceRequestInput(
                String requestType,
                String serviceCategory,
                UUID serviceOfferingId,
                String priceType,
                Boolean requiresOnsiteSurvey,
                Long inspectionFee,
                UUID deviceId,
                UUID orderLineId,
                UUID warrantyId,
                UUID preferredProviderId,
                UUID serviceAddressId,
                String address,
                String issueDescription,
                Instant preferredStart,
                Instant preferredEnd) {
            this(requestType, serviceCategory, serviceOfferingId, priceType, requiresOnsiteSurvey,
                    inspectionFee, deviceId, orderLineId, warrantyId, preferredProviderId,
                    serviceAddressId, address, issueDescription, preferredStart, preferredEnd, null);
        }
    }

    public record RejectServiceRequestInput(
            @NotBlank String reason) {
    }

    public record CancelServiceRequestInput(
            String reason) {
    }

    public record AdjustScopeInput(
            String issueDescription,
            Instant preferredStart,
            Instant preferredEnd,
            UUID providerId) {
    }

    public record SelectFallbackProviderInput(
            UUID providerId,
            UUID serviceOfferingId,
            String priceType,
            Boolean requiresOnsiteSurvey,
            @PositiveOrZero Long inspectionFee,
            String inspectionFeePolicy) {

        public SelectFallbackProviderInput(
                UUID providerId,
                UUID serviceOfferingId,
                String priceType,
                Boolean requiresOnsiteSurvey,
                Long inspectionFee) {
            this(providerId, serviceOfferingId, priceType, requiresOnsiteSurvey, inspectionFee, null);
        }
    }

    public record AcceptedPricing(long itemsTotal, long inspectionFeePaid, long inspectionFeeCredit,
            long totalDueAfterCredit) {
    }

    public record JourneyPayments(long expected, long collected, long refunded, long outstanding) {
    }

    public record ServiceRequestResponse(
            UUID id,
            String requesterProfileId,
            String requesterName,
            String requestType,
            String serviceCategory,
            UUID serviceOfferingId,
            String priceType,
            Long agreedFixedPrice,
            boolean requiresOnsiteSurvey,
            long inspectionFee,
            String inspectionFeePolicy,
            boolean inspectionFeeWarningFlag,
            int fallbackCount,
            String cancelReason,
            String policyVersion,
            UUID deviceId,
            UUID orderLineId,
            UUID warrantyId,
            String warrantyStatus,
            UUID warrantyResponsibleOrgId,
            UUID assignedProviderId,
            String fallbackReason,
            Instant fallbackNotifiedAt,
            UUID diagnosticBookingId,
            UUID repairBookingId,
            UUID acceptedQuotationId,
            AcceptedPricing acceptedPricing,
            JourneyPayments payments,
            String issueDescription,
            Instant preferredStart,
            Instant preferredEnd,
            String address,
            UUID serviceAddressId,
            String wardCode,
            String wardName,
            String provinceCode,
            String provinceName,
            String formattedAddress,
            String status,
            Long version,
            Instant createdAt,
            Instant updatedAt,
            List<UUID> issueMediaIds) {
        public ServiceRequestResponse(
                UUID id, String requesterProfileId, String requesterName, String requestType, String serviceCategory,
                UUID serviceOfferingId, String priceType, Long agreedFixedPrice, boolean requiresOnsiteSurvey,
                long inspectionFee, String inspectionFeePolicy, boolean inspectionFeeWarningFlag, int fallbackCount,
                String cancelReason, String policyVersion, UUID deviceId, UUID orderLineId, UUID warrantyId,
                String warrantyStatus, UUID warrantyResponsibleOrgId, UUID assignedProviderId, String fallbackReason,
                Instant fallbackNotifiedAt, UUID diagnosticBookingId, UUID repairBookingId, UUID acceptedQuotationId,
                AcceptedPricing acceptedPricing, JourneyPayments payments, String issueDescription,
                Instant preferredStart, Instant preferredEnd, String address, UUID serviceAddressId, String wardCode,
                String wardName, String provinceCode, String provinceName, String formattedAddress, String status,
                Long version, Instant createdAt, Instant updatedAt) {
            this(id, requesterProfileId, requesterName, requestType, serviceCategory, serviceOfferingId, priceType,
                    agreedFixedPrice, requiresOnsiteSurvey, inspectionFee, inspectionFeePolicy,
                    inspectionFeeWarningFlag, fallbackCount, cancelReason, policyVersion, deviceId, orderLineId,
                    warrantyId, warrantyStatus, warrantyResponsibleOrgId, assignedProviderId, fallbackReason,
                    fallbackNotifiedAt, diagnosticBookingId, repairBookingId, acceptedQuotationId, acceptedPricing,
                    payments, issueDescription, preferredStart, preferredEnd, address, serviceAddressId, wardCode,
                    wardName, provinceCode, provinceName, formattedAddress, status, version, createdAt, updatedAt,
                    List.of());
        }
    }

    @Transactional
    public ServiceRequestResponse createRequest(String requesterProfileId, String requesterName,
            CreateServiceRequestInput input) {
        long fee = input.inspectionFee() != null ? input.inspectionFee() : 0L;
        if (fee < 0) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "inspectionFee must be >= 0.");
        }
        InspectionFeePolicy feePolicy = resolveFeePolicy(input.inspectionFeePolicy(), fee);
        boolean feeWarningFlag = fee > policyProperties.getInspectionFeeWarningVnd();
        String reqType = input.requestType().trim().toUpperCase();
        boolean isWarranty = "WARRANTY_CLAIM".equals(reqType) || input.warrantyId() != null;
        if (!isWarranty && input.serviceOfferingId() != null && input.serviceAddressId() == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "serviceAddressId is required for offering-specific service requests.");
        }
        if (input.serviceAddressId() == null && (input.address() == null || input.address().isBlank())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Either serviceAddressId or address is required.");
        }

        ResolvedServiceAddress resolvedAddress = input.serviceAddressId() != null
                ? householdClient.resolveUserAddress(input.serviceAddressId(), requesterProfileId)
                : null;
        if (input.serviceAddressId() != null && resolvedAddress == null) {
            throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE,
                    "Unable to verify selected service address.");
        }
        if (!isWarranty && input.serviceOfferingId() != null
                && (resolvedAddress.provinceCode() == null || resolvedAddress.provinceCode().isBlank()
                        || resolvedAddress.wardCode() == null || resolvedAddress.wardCode().isBlank())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "The selected service address is missing verified province or ward codes.");
        }
        String canonicalAddress = resolvedAddress != null
                ? resolvedAddress.formattedAddress()
                : input.address().trim();

        Instant now = Instant.now();
        Instant start = input.preferredStart() != null ? input.preferredStart() : now.plus(2, ChronoUnit.HOURS);
        Instant end = input.preferredEnd() != null ? input.preferredEnd() : start.plus(60, ChronoUnit.MINUTES);
        if (!end.isAfter(start)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "preferredEnd must be after preferredStart.");
        }

        String priceType = (input.priceType() != null && !input.priceType().isBlank())
                ? input.priceType().trim().toUpperCase()
                : "FIXED";
        Long agreedFixedPrice = null;
        boolean onsite = input.requiresOnsiteSurvey() != null && input.requiresOnsiteSurvey();

        UUID resolvedDeviceId = input.deviceId();
        String warrantyStatus = null;
        UUID warrantyOrgId = null;
        UUID assignedProviderId = input.preferredProviderId();
        ProviderGrpcClientAdapter grpc = providerGrpcClientProvider != null
                ? providerGrpcClientProvider.getIfAvailable()
                : null;
        if (!isWarranty) {
            requireActiveCategoryIfVerified(grpc, input.serviceCategory());
        }
        if (!isWarranty && assignedProviderId == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "preferredProviderId is required for directed 1-to-1 ServiceRequest (D-22).");
        }
        String compatibilityMode = null;
        VerifiedOfferingSnapshot serviceSnapshot = null;
        if (assignedProviderId != null) {
            if (grpc != null && grpc.isUserMemberOfProvider(assignedProviderId, requesterProfileId)) {
                throw new DomainException(CommonErrorCode.OPERATION_FORBIDDEN,
                        "Active organization members cannot create a personal service request for their own organization (D-29).");
            }
            if (input.serviceOfferingId() != null) {
                serviceSnapshot = verifyOfferingAuthoritatively(
                        grpc, input.serviceOfferingId(), assignedProviderId, isWarranty, input.serviceCategory(),
                        resolvedAddress != null ? resolvedAddress.provinceCode() : null,
                        resolvedAddress != null ? resolvedAddress.wardCode() : null);
                priceType = serviceSnapshot.priceType();
                agreedFixedPrice = serviceSnapshot.agreedFixedPrice();
                fee = serviceSnapshot.inspectionFee();
                feePolicy = serviceSnapshot.inspectionFeePolicy();
                feeWarningFlag = fee > policyProperties.getInspectionFeeWarningVnd();
                compatibilityMode = serviceSnapshot.compatibilityMode();
            }
        }
        String initialStatus = "AWAITING_PROVIDER";

        VerifiedDeviceDetails verifiedDevice = null;
        if (isWarranty) {
            reqType = "WARRANTY_CLAIM";
            WarrantyCheckStatus check = householdClient.checkWarrantyStatus(input.warrantyId(), requesterProfileId);
            if (resolvedDeviceId == null) {
                resolvedDeviceId = check.deviceId();
            }
            warrantyStatus = check.status();
            warrantyOrgId = check.organizationId();
            if (check.expired() || !check.valid()) {
                initialStatus = "AWAITING_PAID_REPAIR_CONSENT";
                assignedProviderId = null;
            } else {
                assignedProviderId = warrantyOrgId;
                initialStatus = "AWAITING_PROVIDER";
            }
        } else if (resolvedDeviceId != null) {
            verifiedDevice = householdClient.verifyDeviceDetails(resolvedDeviceId, requesterProfileId);
        }
        if (input.serviceOfferingId() != null) {
            boolean allowUnknownForQuoteOrDiagnostic = "QUOTE_REQUIRED".equalsIgnoreCase(priceType) || onsite;
            DeviceCompatibilityEnforcer.enforce(
                    grpc,
                    compatibilityMode,
                    input.serviceOfferingId(),
                    verifiedDevice,
                    isWarranty,
                    allowUnknownForQuoteOrDiagnostic);
        }

        UUID requestId = UUID.randomUUID();
        List<UUID> issueMediaIds = BookingLifecycleService.normalizeIssueMediaIds(input.issueMediaIds());
        ServiceRequestEntity saved = requestRepository.saveAndFlush(ServiceRequestEntity.builder()
                .id(requestId)
                .requesterProfileId(requesterProfileId)
                .requesterName(requesterName)
                .requestType(reqType)
                .serviceCategory(input.serviceCategory().trim())
                .serviceOfferingId(input.serviceOfferingId())
                .providerNameSnapshot(serviceSnapshot != null ? serviceSnapshot.providerName() : null)
                .serviceCategoryNameSnapshot(serviceSnapshot != null ? serviceSnapshot.categoryName() : null)
                .priceType(priceType)
                .agreedFixedPrice(agreedFixedPrice)
                .requiresOnsiteSurvey(onsite)
                .inspectionFee(fee)
                .inspectionFeePolicy(feePolicy.name())
                .inspectionFeeWarningFlag(feeWarningFlag)
                .fallbackCount(0)
                .policyVersion("v1")
                .deviceId(resolvedDeviceId)
                .orderLineId(input.orderLineId())
                .warrantyId(input.warrantyId())
                .warrantyStatus(warrantyStatus)
                .warrantyResponsibleOrgId(warrantyOrgId)
                .assignedProviderId(assignedProviderId)
                .issueDescription(input.issueDescription())
                .preferredStart(start)
                .preferredEnd(end)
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
                .status(initialStatus)
                .statusChangedAt(now)
                .issueMediaIds(new ArrayList<>(issueMediaIds))
                .build());

        workEvidenceStorage.reserveAndEnqueueAttached(
                requesterProfileId,
                assignedProviderId,
                MediaPurpose.PRIVATE_IMAGE.name(),
                "SERVICE_REQUEST",
                requestId,
                issueMediaIds,
                now);

        publishEvent("service.request.created.v1", saved, now);
        return toResponse(saved);
    }

    private InspectionFeePolicy resolveFeePolicy(String rawPolicy, long fee) {
        try {
            InspectionFeePolicy parsed = InspectionFeePolicy.parseOrDefault(rawPolicy, fee);
            if (fee == 0L && parsed != InspectionFeePolicy.NO_FEE && (rawPolicy == null || rawPolicy.isBlank())) {
                return InspectionFeePolicy.NO_FEE;
            }
            return parsed;
        } catch (IllegalArgumentException e) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "inspectionFeePolicy must be NO_FEE, CREDIT_FULL, or NON_CREDITABLE.");
        }
    }

    @Transactional
    public ServiceRequestResponse providerAccept(ActorContext actor, UUID requestId, long fixedPriceIfApplicable) {
        ServiceRequestEntity req = requestRepository.lockById(requestId)
                .orElseThrow(
                        () -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "ServiceRequest not found."));
        UUID providerId = resolveProviderScope(actor, req.getAssignedProviderId());
        if (!"AWAITING_PROVIDER".equals(req.getStatus())) {
            throw new DomainException(CommonErrorCode.CONFLICT, "ServiceRequest is not in AWAITING_PROVIDER state.");
        }
        // Rule 1: Warranty request initially strictly scoped to
        // warrantyResponsibleOrgId unless customer already selected fallback
        if ("WARRANTY_CLAIM".equals(req.getRequestType())
                && req.getAssignedProviderId() != null
                && !req.getAssignedProviderId().equals(providerId)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                    "Only the assigned Warranty Responsible Provider can accept this request.");
        }

        Instant now = Instant.now();
        req.setAssignedProviderId(providerId);

        if ("FIXED".equalsIgnoreCase(req.getPriceType()) || "WARRANTY_CLAIM".equalsIgnoreCase(req.getRequestType())) {
            long price = 0;
            if (!"WARRANTY_CLAIM".equalsIgnoreCase(req.getRequestType())) {
                Long agreed = req.getAgreedFixedPrice();
                if (agreed != null && fixedPriceIfApplicable != 0 && fixedPriceIfApplicable != agreed) {
                    throw new DomainException(CommonErrorCode.CONFLICT, "Giá xác nhận khác giá đã lưu khi khách đặt.");
                }
                if (agreed == null && fixedPriceIfApplicable <= 0) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "Cần xác nhận giá cho yêu cầu cũ chưa có giá lưu.");
                }
                price = agreed != null ? agreed : fixedPriceIfApplicable;
            }
            BookingEntity repairBooking = createLinkedBooking(req, providerId, BookingPurpose.REPAIR, price, now);
            req.setRepairBookingId(repairBooking.getId());
            req.setStatus("BOOKED");
        } else if (req.isRequiresOnsiteSurvey()) {
            BookingEntity diagnosticBooking = createLinkedBooking(
                    req, providerId, BookingPurpose.DIAGNOSTIC, req.getInspectionFee(), now);
            req.setDiagnosticBookingId(diagnosticBooking.getId());
            req.setStatus("DIAGNOSTIC_BOOKED");
        } else {
            req.setStatus("AWAITING_QUOTATION");
        }

        req.setStatusChangedAt(now);
        ServiceRequestEntity saved = requestRepository.saveAndFlush(req);
        publishEvent("service.request.provider.matched.v1", saved, now);
        return toResponse(saved);
    }

    @Transactional
    public ServiceRequestResponse providerReject(ActorContext actor, UUID requestId, String reason) {
        ServiceRequestEntity req = requestRepository.lockById(requestId)
                .orElseThrow(
                        () -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "ServiceRequest not found."));
        resolveProviderScope(actor, req.getAssignedProviderId());
        if (!"AWAITING_PROVIDER".equals(req.getStatus())) {
            throw new DomainException(CommonErrorCode.CONFLICT, "ServiceRequest is not in AWAITING_PROVIDER state.");
        }
        if ("WARRANTY_CLAIM".equals(req.getRequestType())) {
            return triggerWarrantyFallback(actor, requestId, reason);
        }
        Instant now = Instant.now();
        req.setFallbackReason(reason != null && !reason.isBlank() ? reason.trim() : "PROVIDER_REJECTED");
        req.setFallbackNotifiedAt(now);
        req.setStatus("AWAITING_ALTERNATIVE");
        req.setStatusChangedAt(now);
        req.setExpiryWarningNotifiedAt(null);
        ServiceRequestEntity saved = requestRepository.saveAndFlush(req);
        publishEvent("service.request.fallback.available.v1", saved, now);
        return toResponse(saved);
    }

    @Transactional
    public ServiceRequestResponse triggerWarrantyFallback(ActorContext actor, UUID requestId, String reason) {
        ServiceRequestEntity req = requestRepository.lockById(requestId)
                .orElseThrow(
                        () -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "ServiceRequest not found."));
        resolveProviderScope(actor, req.getAssignedProviderId());
        if (!"AWAITING_PROVIDER".equals(req.getStatus())) {
            throw new DomainException(CommonErrorCode.CONFLICT, "ServiceRequest is not in AWAITING_PROVIDER state.");
        }
        Instant now = Instant.now();
        req.setFallbackReason(reason != null && !reason.isBlank() ? reason.trim() : "PROVIDER_REJECTED");
        req.setFallbackNotifiedAt(now);
        req.setStatus("AWAITING_WARRANTY_FALLBACK_CONSENT");
        req.setStatusChangedAt(now);
        req.setExpiryWarningNotifiedAt(null);
        ServiceRequestEntity saved = requestRepository.saveAndFlush(req);
        publishEvent("warranty.request.fallback.available.v1", saved, now);
        return toResponse(saved);
    }

    @Transactional
    public ServiceRequestResponse customerSelectFallbackProvider(
            String requesterProfileId,
            UUID requestId,
            SelectFallbackProviderInput input) {
        ServiceRequestEntity req = requestRepository.lockById(requestId)
                .orElseThrow(
                        () -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "ServiceRequest not found."));
        if (!req.getRequesterProfileId().equals(requesterProfileId)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        if (!Set.of(
                "AWAITING_ALTERNATIVE",
                "QUOTATION_REJECTED",
                "AWAITING_WARRANTY_FALLBACK_CONSENT",
                "AWAITING_PAID_REPAIR_CONSENT").contains(req.getStatus())) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "ServiceRequest is not awaiting fallback or alternative provider selection.");
        }
        if (req.getFallbackCount() >= MAX_FALLBACK_ROUNDS) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Maximum fallback/re-quote limit (" + MAX_FALLBACK_ROUNDS
                            + ") reached for this ServiceRequest (D-24).");
        }
        if (input.providerId() == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "providerId is required.");
        }
        Long fallbackFixedPrice = null;
        VerifiedOfferingSnapshot fallbackSnapshot = null;
        String fallbackPriceType = input.priceType();
        long fee = input.inspectionFee() != null ? input.inspectionFee() : req.getInspectionFee();
        if (fee < 0) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "inspectionFee must be >= 0.");
        }
        InspectionFeePolicy feePolicy = input.inspectionFeePolicy() != null && !input.inspectionFeePolicy().isBlank()
                ? resolveFeePolicy(input.inspectionFeePolicy(), fee)
                : resolveFeePolicy(req.getInspectionFeePolicy(), fee);
        ProviderGrpcClientAdapter grpc = providerGrpcClientProvider != null
                ? providerGrpcClientProvider.getIfAvailable()
                : null;
        if (grpc != null && grpc.isUserMemberOfProvider(input.providerId(), requesterProfileId)) {
            throw new DomainException(CommonErrorCode.OPERATION_FORBIDDEN,
                    "Active organization members cannot select their own organization (D-29).");
        }
        boolean isWarranty = "WARRANTY_CLAIM".equalsIgnoreCase(req.getRequestType())
                && !"AWAITING_PAID_REPAIR_CONSENT".equals(req.getStatus());
        if (!isWarranty) {
            requireActiveCategoryIfVerified(grpc, req.getServiceCategory());
        }
        if (input.serviceOfferingId() != null) {
            fallbackSnapshot = verifyOfferingAuthoritatively(
                    grpc, input.serviceOfferingId(), input.providerId(), isWarranty, req.getServiceCategory(),
                    req.getProvinceCode(), req.getWardCode());
            fallbackPriceType = fallbackSnapshot.priceType();
            fallbackFixedPrice = fallbackSnapshot.agreedFixedPrice();
            fee = fallbackSnapshot.inspectionFee();
            feePolicy = fallbackSnapshot.inspectionFeePolicy();
            boolean allowUnknownForQuoteOrDiagnostic = "QUOTE_REQUIRED".equalsIgnoreCase(fallbackPriceType)
                    || Boolean.TRUE.equals(input.requiresOnsiteSurvey())
                    || req.isRequiresOnsiteSurvey();
            VerifiedDeviceDetails verifiedDevice = !isWarranty && req.getDeviceId() != null
                    ? householdClient.verifyDeviceDetails(req.getDeviceId(), requesterProfileId)
                    : null;
            DeviceCompatibilityEnforcer.enforce(
                    grpc,
                    fallbackSnapshot.compatibilityMode(),
                    input.serviceOfferingId(),
                    verifiedDevice,
                    isWarranty,
                    allowUnknownForQuoteOrDiagnostic);
        }
        if ("AWAITING_PAID_REPAIR_CONSENT".equals(req.getStatus())) {
            req.setRequestType("PAID_REPAIR");
        }
        Instant now = Instant.now();
        boolean serviceSelectionChanged = !java.util.Objects.equals(input.providerId(), req.getAssignedProviderId())
                || (input.serviceOfferingId() != null
                        && !input.serviceOfferingId().equals(req.getServiceOfferingId()));
        if (input.serviceOfferingId() != null || !input.providerId().equals(req.getAssignedProviderId())) {
            req.setServiceOfferingId(input.serviceOfferingId());
            req.setAgreedFixedPrice(fallbackFixedPrice);
        }
        req.setAssignedProviderId(input.providerId());
        if (fallbackSnapshot != null) {
            req.setProviderNameSnapshot(fallbackSnapshot.providerName());
            req.setServiceCategoryNameSnapshot(fallbackSnapshot.categoryName());
        } else if (serviceSelectionChanged) {
            req.setProviderNameSnapshot(null);
            req.setServiceCategoryNameSnapshot(null);
        }
        if (fallbackPriceType != null && !fallbackPriceType.isBlank()) {
            req.setPriceType(fallbackPriceType.trim().toUpperCase());
            if (!"FIXED".equals(req.getPriceType()))
                req.setAgreedFixedPrice(null);
        }
        if (input.requiresOnsiteSurvey() != null) {
            req.setRequiresOnsiteSurvey(input.requiresOnsiteSurvey());
        }
        req.setInspectionFee(fee);
        req.setInspectionFeePolicy(feePolicy.name());
        req.setInspectionFeeWarningFlag(fee > policyProperties.getInspectionFeeWarningVnd());
        req.setFallbackCount(req.getFallbackCount() + 1);
        req.setStatus("AWAITING_PROVIDER");
        req.setStatusChangedAt(now);
        req.setExpiryWarningNotifiedAt(null);
        return toResponse(requestRepository.saveAndFlush(req));
    }

    @Transactional
    public ServiceRequestResponse adjustScope(
            String requesterProfileId,
            UUID requestId,
            AdjustScopeInput input) {
        ServiceRequestEntity req = requestRepository.lockById(requestId)
                .orElseThrow(
                        () -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "ServiceRequest not found."));
        if (!req.getRequesterProfileId().equals(requesterProfileId)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        if (!"QUOTATION_REJECTED".equals(req.getStatus()) && !"AWAITING_ALTERNATIVE".equals(req.getStatus())) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Scope can only be adjusted when ServiceRequest is QUOTATION_REJECTED or AWAITING_ALTERNATIVE.");
        }
        if (req.getFallbackCount() >= MAX_FALLBACK_ROUNDS) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Maximum fallback/re-quote limit (" + MAX_FALLBACK_ROUNDS
                            + ") reached for this ServiceRequest (D-24).");
        }
        if (input != null) {
            if (input.issueDescription() != null && !input.issueDescription().isBlank()) {
                req.setIssueDescription(input.issueDescription().trim());
            }
            if (input.preferredStart() != null) {
                req.setPreferredStart(input.preferredStart());
            }
            if (input.preferredEnd() != null) {
                if (!input.preferredEnd().isAfter(req.getPreferredStart())) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "preferredEnd must be after preferredStart.");
                }
                req.setPreferredEnd(input.preferredEnd());
            }
            if (input.providerId() != null) {
                if (providerGrpcClientProvider != null) {
                    ProviderGrpcClientAdapter grpc = providerGrpcClientProvider.getIfAvailable();
                    if (grpc != null && grpc.isUserMemberOfProvider(input.providerId(), requesterProfileId)) {
                        throw new DomainException(CommonErrorCode.OPERATION_FORBIDDEN,
                                "Active organization members cannot select their own organization (D-29).");
                    }
                    if (!"WARRANTY_CLAIM".equalsIgnoreCase(req.getRequestType())) {
                        requireActiveCategoryIfVerified(grpc, req.getServiceCategory());
                    }
                }
                if (!input.providerId().equals(req.getAssignedProviderId())) {
                    req.setAgreedFixedPrice(null);
                    req.setServiceOfferingId(null);
                }
                req.setAssignedProviderId(input.providerId());
            }
        }
        Instant now = Instant.now();
        req.setRejectedProviderIds(null);
        req.setFallbackCount(req.getFallbackCount() + 1);
        req.setStatus("AWAITING_PROVIDER");
        req.setStatusChangedAt(now);
        req.setExpiryWarningNotifiedAt(null);
        return toResponse(requestRepository.saveAndFlush(req));
    }

    @Transactional
    public ServiceRequestResponse cancelServiceRequest(
            String requesterProfileId,
            UUID requestId,
            String reason) {
        ServiceRequestEntity req = requestRepository.lockById(requestId)
                .orElseThrow(
                        () -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "ServiceRequest not found."));
        if (!req.getRequesterProfileId().equals(requesterProfileId)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        if (Set.of("BOOKED", "CANCELLED", "EXPIRED").contains(req.getStatus())) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "ServiceRequest in status " + req.getStatus() + " cannot be cancelled.");
        }
        Instant now = Instant.now();
        String cancelReason = reason != null && !reason.isBlank() ? reason.trim() : "Customer cancelled";
        if ("DIAGNOSTIC_BOOKED".equals(req.getStatus()) && req.getDiagnosticBookingId() != null) {
            BookingEntity diag = bookingRepository.lockById(req.getDiagnosticBookingId()).orElse(null);
            if (diag != null && BookingPurpose.DIAGNOSTIC.name().equals(diag.getPurpose())) {
                if ("IN_PROGRESS".equals(diag.getStatus()) || "WAITING_FOR_PARTS".equals(diag.getStatus())) {
                    throw new DomainException(CommonErrorCode.CONFLICT,
                            "Lịch khảo sát đang thực hiện, không thể hủy yêu cầu.");
                }
                if ("REQUESTED".equals(diag.getStatus()) || "ASSIGNED".equals(diag.getStatus())) {
                    BookingLifecycleService lifecycle = bookingLifecycleServiceProvider != null
                            ? bookingLifecycleServiceProvider.getIfAvailable()
                            : null;
                    boolean hasArrived = lifecycle != null
                            ? lifecycle.hasTechnicianArrived(diag)
                            : diag.getArrivedAt() != null;
                    if (hasArrived) {
                        throw new DomainException(CommonErrorCode.CONFLICT,
                                "Kỹ thuật viên đã đến khảo sát, không thể hủy yêu cầu.");
                    }
                    String prevDiagStatus = diag.getStatus();
                    if (lifecycle != null) {
                        lifecycle.releaseActiveAllocationIfPresent(diag, "ServiceRequest cancelled: " + cancelReason);
                    } else {
                        diag.setActiveAllocationOperationId(null);
                        diag.setAssignedTechnicianId(null);
                        diag.setAssignedTechnicianProfileId(null);
                        diag.setAssignedTechnicianName(null);
                        diag.setAllocationStatus("UNALLOCATED");
                    }
                    BookingLifecycleService.clearPendingReschedule(diag);
                    diag.setStatus("CANCELLED");
                    diag.setUpdatedAt(now);
                    BookingEntity savedDiag = bookingRepository.saveAndFlush(diag);
                    if (lifecycle != null) {
                        lifecycle.recordHistory(savedDiag.getId(), prevDiagStatus, "CANCELLED",
                                requesterProfileId, "ServiceRequest cancelled: " + cancelReason);
                        lifecycle.publishDomainEvent(DomainEventContracts.BOOKING_CANCELLED, savedDiag);
                    }
                }
            }
        }
        for (QuotationEntity q : quotationRepository.findByServiceRequestIdAndQuoteKindOrderByVersionDesc(requestId,
                "INITIAL")) {
            if ("SENT".equals(q.getStatus())) {
                q.setStatus("EXPIRED");
                quotationRepository.save(q);
            }
        }
        req.setStatus("CANCELLED");
        req.setCancelReason(cancelReason);
        req.setStatusChangedAt(now);
        return toResponse(requestRepository.saveAndFlush(req));
    }

    private record VerifiedOfferingSnapshot(
            String priceType,
            Long agreedFixedPrice,
            long inspectionFee,
            InspectionFeePolicy inspectionFeePolicy,
            String compatibilityMode,
            String providerName,
            String categoryName) {
    }

    private void requireActiveCategoryIfVerified(ProviderGrpcClientAdapter grpc, String serviceCategory) {
        if (grpc == null || serviceCategory == null || serviceCategory.isBlank()) {
            return;
        }
        com.homecare.provider.v1.GetServiceCategoryResponse category;
        try {
            category = grpc.getServiceCategory(serviceCategory);
        } catch (DomainException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE,
                    "Unable to verify service category.");
        }
        if (category == null) {
            return;
        }
        if (!category.getFound()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Unknown ServiceCategory: " + serviceCategory);
        }
        if (!category.getActive()) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "ServiceCategory is inactive: " + category.getCode());
        }
    }

    private VerifiedOfferingSnapshot verifyOfferingAuthoritatively(
            ProviderGrpcClientAdapter grpc,
            UUID serviceOfferingId,
            UUID expectedProviderId,
            boolean isWarranty,
            String expectedCategory,
            String provinceCode,
            String wardCode) {
        if (grpc == null) {
            throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE,
                    "Unable to verify selected service offering.");
        }
        if (!isWarranty && (provinceCode == null || provinceCode.isBlank()
                || wardCode == null || wardCode.isBlank())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "A verified service address is required to check offering coverage.");
        }
        VerifyOfferingResponse offering;
        try {
            offering = !isWarranty
                    ? grpc.verifyOffering(serviceOfferingId, provinceCode, wardCode)
                    : grpc.verifyOffering(serviceOfferingId);
        } catch (DomainException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE,
                    "Unable to verify selected service offering.");
        }
        if (offering == null) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Selected service offering is not active.");
        }
        boolean available = offering.getActive()
                || (isWarranty && offering.getCategoryInactive() && offering.getWarrantyEligible());
        if (!available) {
            String message = offering != null && offering.getCategoryInactive()
                    ? "Selected service category is inactive."
                    : "Selected service offering is not active.";
            throw new DomainException(CommonErrorCode.CONFLICT, message);
        }
        if (!isWarranty && !offering.getCoverageChecked()) {
            throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE,
                    "Unable to verify offering coverage for the selected address.");
        }
        if (!isWarranty && !offering.getCoverageMatched()) {
            throw new DomainException(HttpStatus.CONFLICT, "OUTSIDE_COVERAGE",
                    "Địa chỉ đã chọn nằm ngoài khu vực phục vụ của dịch vụ này.");
        }
        if (offering.getProviderId().isBlank()
                || !expectedProviderId.toString().equals(offering.getProviderId())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "serviceOfferingId does not belong to selected provider.");
        }
        String offeringCategory = offering.getCategory() == null ? "" : offering.getCategory().trim();
        if (!offeringCategory.isBlank()
                && expectedCategory != null
                && !expectedCategory.isBlank()
                && !offeringCategory.equalsIgnoreCase(expectedCategory.trim())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Selected serviceOfferingId does not match serviceCategory " + expectedCategory + ".");
        }
        if (offering.getInspectionFee() < 0) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "inspectionFee must be >= 0.");
        }
        String resolvedPriceType = !offering.getPriceType().isBlank()
                ? offering.getPriceType().trim().toUpperCase()
                : "FIXED";
        Long resolvedFixedPrice = "FIXED".equals(resolvedPriceType) ? offering.getBasePrice() : null;
        if ("FIXED".equals(resolvedPriceType)) {
            return new VerifiedOfferingSnapshot(
                    resolvedPriceType, resolvedFixedPrice, 0L, InspectionFeePolicy.NO_FEE,
                    offering.getCompatibilityMode(), offering.getProviderName(), offering.getCategoryName());
        }
        long resolvedFee = offering.getInspectionFee();
        String rawPolicy = offering.getInspectionFeePolicy();
        InspectionFeePolicy resolvedPolicy = (rawPolicy == null || rawPolicy.isBlank())
                ? (resolvedFee > 0 ? InspectionFeePolicy.CREDIT_FULL : InspectionFeePolicy.NO_FEE)
                : resolveFeePolicy(rawPolicy, resolvedFee);
        if (resolvedPolicy == InspectionFeePolicy.NO_FEE) {
            resolvedFee = 0L;
        }
        return new VerifiedOfferingSnapshot(
                resolvedPriceType, null, resolvedFee, resolvedPolicy, offering.getCompatibilityMode(),
                offering.getProviderName(), offering.getCategoryName());
    }

    void lockServiceRequest(UUID serviceRequestId) {
        if (serviceRequestId != null) {
            requestRepository.lockById(serviceRequestId);
        }
    }

    @Transactional
    void syncAfterDiagnosticBookingCancelled(UUID serviceRequestId, boolean cancelledByProvider, String reason,
            Instant now) {
        if (serviceRequestId == null) {
            return;
        }
        requestRepository.lockById(serviceRequestId).ifPresent(req -> {
            if (!"DIAGNOSTIC_BOOKED".equals(req.getStatus())) {
                return;
            }
            if (cancelledByProvider) {
                req.setStatus("AWAITING_ALTERNATIVE");
                req.setFallbackReason("DIAGNOSTIC_BOOKING_CANCELLED");
                req.setFallbackNotifiedAt(now);
                req.setExpiryWarningNotifiedAt(null);
                req.setStatusChangedAt(now);
                ServiceRequestEntity saved = requestRepository.saveAndFlush(req);
                publishEvent("service.request.fallback.available.v1", saved, now);
            } else {
                req.setStatus("CANCELLED");
                req.setCancelReason(
                        reason != null && !reason.isBlank() ? reason.trim() : "Diagnostic booking cancelled");
                req.setStatusChangedAt(now);
                requestRepository.saveAndFlush(req);
            }
        });
    }

    @Transactional
    void markAwaitingQuotationAfterSurvey(UUID serviceRequestId, Instant now) {
        if (serviceRequestId == null) {
            return;
        }
        requestRepository.lockById(serviceRequestId).ifPresent(req -> {
            if ("DIAGNOSTIC_BOOKED".equals(req.getStatus())) {
                req.setStatus("AWAITING_QUOTATION");
                req.setStatusChangedAt(now);
                requestRepository.saveAndFlush(req);
            }
        });
    }

    @Transactional
    public void reopenForFallbackAfterNoShow(UUID serviceRequestId, String reason, Instant now) {
        if (serviceRequestId == null) {
            return;
        }
        requestRepository.lockById(serviceRequestId).ifPresent(req -> {
            req.setStatus("AWAITING_ALTERNATIVE");
            req.setFallbackReason(reason != null && !reason.isBlank() ? reason.trim() : "TECHNICIAN_NO_SHOW");
            req.setFallbackNotifiedAt(now);
            req.setStatusChangedAt(now);
            req.setExpiryWarningNotifiedAt(null);
            requestRepository.saveAndFlush(req);
            String eventType = "WARRANTY_CLAIM".equals(req.getRequestType())
                    ? "warranty.request.fallback.available.v1"
                    : "service.request.fallback.available.v1";
            publishEvent(eventType, req, now);
        });
    }

    public static Set<String> parseRejectedProviders(String raw) {
        if (raw == null || raw.isBlank()) {
            return new LinkedHashSet<>();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    @Transactional(readOnly = true)
    public PageResponse<ServiceRequestResponse> listRequests(ActorContext actor, int page, int size) {
        PageResponse.validate(page, size);
        PageRequest pageable = PageRequest.of(page - 1, size, Sort.by("createdAt").descending());
        Page<ServiceRequestEntity> result;
        if (actor.mode() == AccessMode.ORGANIZATION && actor.organizationId() != null) {
            // Rule 1: Org only sees requests assigned to its organizationId
            result = requestRepository.findByAssignedProviderIdOrderByCreatedAtDesc(actor.organizationId(), pageable);
        } else {
            result = requestRepository.findByRequesterProfileIdOrderByCreatedAtDesc(actor.userId(), pageable);
        }
        var acceptedIds = result.stream().map(ServiceRequestEntity::getAcceptedQuotationId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        Map<UUID, QuotationEntity> acceptedQuotes = quotationRepository.findAllById(acceptedIds).stream()
                .collect(Collectors.toMap(QuotationEntity::getId, quote -> quote));
        var summaries = summarizePayments(result.getContent());
        return PageResponse.of(result.map(request -> toResponse(request,
                acceptedQuotes.get(request.getAcceptedQuotationId()), summaries.get(request.getId()))).getContent(),
                page, size, result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public ServiceRequestResponse getRequest(ActorContext actor, UUID requestId) {
        ServiceRequestEntity req = requestRepository.findById(requestId)
                .orElseThrow(
                        () -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "ServiceRequest not found."));
        if (actor.mode() == AccessMode.ORGANIZATION) {
            if (req.getAssignedProviderId() == null || !req.getAssignedProviderId().equals(actor.organizationId())) {
                throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
            }
        } else if (!actor.isGlobalAdmin() && !req.getRequesterProfileId().equals(actor.userId())) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        return toResponse(req);
    }

    public BookingEntity createLinkedBooking(
            ServiceRequestEntity req,
            UUID providerId,
            BookingPurpose purpose,
            long quotedPrice,
            Instant now) {
        return createLinkedBooking(req, providerId, purpose, quotedPrice, now,
                req.getPreferredStart(), req.getPreferredEnd());
    }

    BookingEntity createLinkedBooking(
            ServiceRequestEntity req, UUID providerId, BookingPurpose purpose, long quotedPrice,
            Instant now, Instant preferredStart, Instant preferredEnd) {
        UUID serviceId = req.getServiceOfferingId() != null ? req.getServiceOfferingId() : req.getId();
        return bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID())
                .requesterProfileId(req.getRequesterProfileId())
                .requesterName(req.getRequesterName())
                .serviceId(serviceId)
                .serviceName(req.getServiceCategory() + " (" + purpose.name() + ")")
                .providerName(req.getProviderNameSnapshot())
                .serviceCategoryCode(req.getServiceCategory())
                .serviceCategoryName(req.getServiceCategoryNameSnapshot())
                .providerId(providerId)
                .preferredProviderId(providerId)
                .bookingType("WARRANTY_CLAIM".equals(req.getRequestType()) ? "WARRANTY_CLAIM" : "STANDARD")
                .serviceRequestId(req.getId())
                .purpose(purpose.name())
                .orderLineId(req.getOrderLineId())
                .warrantyId(req.getWarrantyId())
                .deviceId(req.getDeviceId())
                .deviceType(req.getServiceCategory())
                .preferredStart(preferredStart)
                .preferredEnd(preferredEnd)
                .address(req.getAddress())
                .serviceAddressId(req.getServiceAddressId())
                .recipientName(req.getRecipientName())
                .phoneNumber(req.getPhoneNumber())
                .addressLine(req.getAddressLine())
                .wardCode(req.getWardCode())
                .wardName(req.getWardName())
                .provinceCode(req.getProvinceCode())
                .provinceName(req.getProvinceName())
                .formattedAddress(req.getFormattedAddress())
                .latitude(req.getLatitude())
                .longitude(req.getLongitude())
                .notes(req.getIssueDescription())
                .issueMediaIds(
                        req.getIssueMediaIds() != null ? new ArrayList<>(req.getIssueMediaIds()) : new ArrayList<>())
                .status("REQUESTED")
                .allocationStatus("UNALLOCATED")
                .quotedPrice(quotedPrice)
                .inspectionFeePolicy(req.getInspectionFeePolicy() != null ? req.getInspectionFeePolicy()
                        : InspectionFeePolicy.NO_FEE.name())
                .createdAt(now)
                .updatedAt(now)
                .build());
    }

    private UUID resolveProviderScope(ActorContext actor, UUID assignedProviderId) {
        if (actor.isGlobalAdmin() && assignedProviderId != null) {
            return assignedProviderId;
        }
        if (actor.mode() != AccessMode.ORGANIZATION || actor.organizationId() == null) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                    "Organization context is required for provider actions.");
        }
        if (assignedProviderId != null && !assignedProviderId.equals(actor.organizationId())) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                    "Not the assigned provider for this ServiceRequest.");
        }
        return actor.organizationId();
    }

    public void publishEvent(String eventType, ServiceRequestEntity req, Instant now) {
        UUID eventId = UUID.randomUUID();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("serviceRequestId", req.getId());
        data.put("requesterProfileId", req.getRequesterProfileId());
        data.put("requestType", req.getRequestType());
        data.put("serviceCategory", req.getServiceCategory());
        data.put("assignedProviderId", req.getAssignedProviderId());
        data.put("status", req.getStatus());
        data.put("fallbackReason", req.getFallbackReason());
        data.put("deviceId", req.getDeviceId());
        data.put("warrantyId", req.getWarrantyId());

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(DomainEventContracts.FIELD_EVENT_ID, eventId);
        envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, eventType);
        envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
        envelope.put(DomainEventContracts.FIELD_PRODUCER, "booking-service");
        envelope.put("correlationId", req.getId());
        envelope.put(DomainEventContracts.FIELD_DATA, data);

        String payload;
        try {
            payload = objectMapper.writeValueAsString(envelope);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize service request outbox payload", e);
        }

        outboxRepository.save(BookingOutboxEventEntity.builder()
                .id(eventId)
                .aggregateType("ServiceRequest")
                .aggregateId(req.getId())
                .eventType(eventType)
                .routingKey(eventType)
                .payloadJson(payload)
                .status(EntityStatus.PENDING.name())
                .retryCount(0)
                .nextAttemptAt(now)
                .createdAt(now)
                .build());
    }

    public ServiceRequestResponse toResponse(ServiceRequestEntity r) {
        var quote = r.getAcceptedQuotationId() == null ? null
                : quotationRepository.findById(r.getAcceptedQuotationId()).orElse(null);
        return toResponse(r, quote, summarizePayments(List.of(r)).get(r.getId()));
    }

    private Map<UUID, JourneyPayments> summarizePayments(List<ServiceRequestEntity> requests) {
        var ids = requests.stream()
                .flatMap(r -> java.util.stream.Stream.of(r.getDiagnosticBookingId(), r.getRepairBookingId()))
                .filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty())
            return Map.of();
        var bookings = bookingRepository.findAllById(ids).stream()
                .collect(Collectors.toMap(BookingEntity::getId, booking -> booking));
        var payments = bookingPaymentRepository.findByBookingIdIn(ids).stream()
                .collect(Collectors.groupingBy(BookingPaymentEntity::getBookingId));
        Map<UUID, JourneyPayments> result = new java.util.HashMap<>();
        for (var request : requests) {
            long expected = 0, collected = 0, refunded = 0, outstanding = 0;
            boolean hasBooking = false;
            for (UUID id : new UUID[] { request.getDiagnosticBookingId(), request.getRepairBookingId() }) {
                var booking = bookings.get(id);
                if (booking == null || !request.getId().equals(booking.getServiceRequestId()))
                    continue;
                hasBooking = true;
                long bookingCollected = 0, bookingRefunded = 0;
                for (var payment : payments.getOrDefault(id, List.of())) {
                    if (payment.getRefundOf() == null)
                        bookingCollected = Math.addExact(bookingCollected, payment.getAmount());
                    else
                        bookingRefunded = Math.addExact(bookingRefunded, payment.getAmount());
                }
                long charge = BookingPaymentService.expectedCharge(booking);
                expected = Math.addExact(expected, charge);
                collected = Math.addExact(collected, bookingCollected);
                refunded = Math.addExact(refunded, bookingRefunded);
                outstanding = Math.addExact(outstanding, Math.max(0, charge - (bookingCollected - bookingRefunded)));
            }
            if (hasBooking)
                result.put(request.getId(), new JourneyPayments(expected, collected, refunded, outstanding));
        }
        return result;
    }

    private ServiceRequestResponse toResponse(ServiceRequestEntity r, QuotationEntity quote, JourneyPayments payments) {
        var pricing = quote != null && "INITIAL".equals(quote.getQuoteKind())
                && "ACCEPTED".equals(quote.getStatus()) && r.getId().equals(quote.getServiceRequestId())
                        ? new AcceptedPricing(quote.getItemsTotal(), quote.getInspectionFeePaid(),
                                quote.getInspectionFeeCredit(), quote.getTotalDueAfterCredit())
                        : null;
        return new ServiceRequestResponse(
                r.getId(),
                r.getRequesterProfileId(),
                r.getRequesterName(),
                r.getRequestType(),
                r.getServiceCategory(),
                r.getServiceOfferingId(),
                r.getPriceType(),
                r.getAgreedFixedPrice(),
                r.isRequiresOnsiteSurvey(),
                r.getInspectionFee(),
                r.getInspectionFeePolicy(),
                r.isInspectionFeeWarningFlag(),
                r.getFallbackCount(),
                r.getCancelReason(),
                r.getPolicyVersion(),
                r.getDeviceId(),
                r.getOrderLineId(),
                r.getWarrantyId(),
                r.getWarrantyStatus(),
                r.getWarrantyResponsibleOrgId(),
                r.getAssignedProviderId(),
                r.getFallbackReason(),
                r.getFallbackNotifiedAt(),
                r.getDiagnosticBookingId(),
                r.getRepairBookingId(),
                r.getAcceptedQuotationId(),
                pricing,
                payments,
                r.getIssueDescription(),
                r.getPreferredStart(),
                r.getPreferredEnd(),
                r.getAddress(),
                r.getServiceAddressId(),
                r.getWardCode(),
                r.getWardName(),
                r.getProvinceCode(),
                r.getProvinceName(),
                r.getFormattedAddress(),
                r.getStatus(),
                r.getVersion(),
                r.getCreatedAt(),
                r.getUpdatedAt(),
                r.getIssueMediaIds() != null ? List.copyOf(r.getIssueMediaIds()) : List.of());
    }

    @Transactional(readOnly = true)
    public IssueMediaUrlResponse resolveIssueMediaUrl(UUID requestId, UUID mediaId, ActorContext actor) {
        ServiceRequestResponse req = getRequest(actor, requestId);
        if (mediaId == null || req.issueMediaIds() == null || !req.issueMediaIds().contains(mediaId)) {
            throw new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND,
                    "Issue media not found on this service request.");
        }
        String url = workEvidenceStorage.createSignedUrlForMedia(mediaId, null, null, 300);
        if (url == null || url.isBlank()) {
            throw new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Issue media URL unavailable.");
        }
        return new IssueMediaUrlResponse(mediaId, url);
    }
}
