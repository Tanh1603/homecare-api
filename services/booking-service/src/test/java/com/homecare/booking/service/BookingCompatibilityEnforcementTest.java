package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.HouseholdVerificationClient.ResolvedServiceAddress;
import com.homecare.booking.client.HouseholdVerificationClient.VerifiedDeviceDetails;
import com.homecare.booking.client.HouseholdVerificationClient.WarrantyCheckStatus;
import com.homecare.booking.client.HouseholdVerificationClient.WarrantyVerificationResult;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.client.ProviderGrpcClientAdapter.AvailabilityPreviewResult;
import com.homecare.booking.client.ProviderGrpcClientAdapter.CompatibilityCheckResult;
import com.homecare.booking.dto.BookingDtos.AvailabilityPreviewRequest;
import com.homecare.booking.dto.BookingDtos.BookingResponse;
import com.homecare.booking.dto.BookingDtos.CreateBookingRequest;
import com.homecare.booking.dto.BookingDtos.IssueMediaUrlResponse;
import com.homecare.booking.exception.BookingErrorCode;
import com.homecare.booking.service.ServiceRequestService.CreateServiceRequestInput;
import com.homecare.booking.service.ServiceRequestService.ServiceRequestResponse;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.idempotency.IdempotencyService;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.provider.v1.GetServiceCategoryResponse;
import com.homecare.provider.v1.VerifyOfferingResponse;
import io.grpc.Status;
import java.util.Set;

@SpringBootTest
@ActiveProfiles("test")
class BookingCompatibilityEnforcementTest {

    @BeforeEach
    void configureMarketplaceFixtures() {
        MarketplaceBookingTestFixtures.stubSavedAddressAndCoverage(
                householdVerificationClient, providerGrpcClient);
    }

    @Autowired
    private BookingLifecycleService bookingLifecycleService;

    @Autowired
    private BookingAvailabilityPreviewService availabilityPreviewService;

    @Autowired
    private IdempotencyService idempotencyService;

    @Autowired
    private ServiceRequestService serviceRequestService;

    @MockitoBean
    private ProviderGrpcClientAdapter providerGrpcClient;

    @MockitoBean
    private HouseholdVerificationClient householdVerificationClient;

    @MockitoBean
    private WorkEvidenceStoragePort workEvidenceStorage;

    @Test
    void bookingRejectsIncompatibleAndUnknownDevicesButAllowsCompatibleAndWarrantyClaim() {
        UUID serviceId = UUID.randomUUID();
        UUID providerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID techId = UUID.fromString("44444444-4444-4444-4444-444444444401");
        UUID deviceId = UUID.randomUUID();

        when(householdVerificationClient.verifyDeviceDetails(eq(deviceId), anyString()))
                .thenReturn(new VerifiedDeviceDetails(
                        deviceId, "AIR_CONDITIONER", "Daikin", "FTC35", "{\"cooling_capacity_btu\":12000}"));
        when(providerGrpcClient.verifyOffering(serviceId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setProviderId(providerId.toString())
                        .setName("Vệ sinh AC Inverter")
                        .setBasePrice(280_000L)
                        .setActive(true)
                        .setCategory("AC_CLEANING_MAINTENANCE")
                        .setEstimatedDurationMinutes(60)
                        .setCompatibilityMode("RESTRICTED")
                        .build());

        // 1. INCOMPATIBLE rejected
        when(providerGrpcClient.checkDeviceCompatibility(
                eq(serviceId), eq("AIR_CONDITIONER"), eq("Daikin"), eq("FTC35"), anyString()))
                .thenReturn(new CompatibilityCheckResult(
                        "INCOMPATIBLE", List.of("Công suất thiết bị vượt giới hạn gói."), List.of()));

        assertThatThrownBy(() -> bookingLifecycleService.createBooking(
                "cust-compat-1",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceId(deviceId)
                        .deviceType("AIR_CONDITIONER")
                        .preferredStart(Instant.now().plus(3, ChronoUnit.HOURS))
                        .address("123 Lê Lợi")
                        .notes("Bảo dưỡng")
                        .build())))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo("DEVICE_INCOMPATIBLE"));

        // 2. UNKNOWN rejected (fail-closed)
        when(providerGrpcClient.checkDeviceCompatibility(
                eq(serviceId), eq("AIR_CONDITIONER"), eq("Daikin"), eq("FTC35"), anyString()))
                .thenReturn(new CompatibilityCheckResult(
                        "UNKNOWN", List.of("Thiếu thông số công suất"), List.of("cooling_capacity_btu")));

        assertThatThrownBy(() -> bookingLifecycleService.createBooking(
                "cust-compat-1",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceId(deviceId)
                        .deviceType("AIR_CONDITIONER")
                        .preferredStart(Instant.now().plus(3, ChronoUnit.HOURS))
                        .address("123 Lê Lợi")
                        .notes("Bảo dưỡng")
                        .build())))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo("DEVICE_COMPATIBILITY_UNKNOWN"));

        // 3. COMPATIBLE succeeds
        when(providerGrpcClient.checkDeviceCompatibility(
                eq(serviceId), eq("AIR_CONDITIONER"), eq("Daikin"), eq("FTC35"), anyString()))
                .thenReturn(new CompatibilityCheckResult("COMPATIBLE", List.of(), List.of()));
        when(providerGrpcClient.allocateTechnician(any(), anyString(), any(), any(), anyString(), any(), any(), any(), anyBoolean(), ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(techId.toString())
                        .setTechnicianProfileId("demo-technician")
                        .setTechnicianName("Trần Văn Kỹ Thuật")
                        .setProviderId(providerId.toString())
                        .build());

        BookingResponse ok = bookingLifecycleService.createBooking(
                "cust-compat-1",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceId(deviceId)
                        .deviceType("AIR_CONDITIONER")
                        .preferredStart(Instant.now().plus(3, ChronoUnit.HOURS))
                        .address("123 Lê Lợi")
                        .notes("Bảo dưỡng")
                        .build()));
        assertThat(ok.id()).isNotNull();

        // 4. WARRANTY_CLAIM bypasses paid offering compatibility restriction
        UUID warrantyId = UUID.randomUUID();
        when(householdVerificationClient.verifyWarranty(eq(warrantyId), anyString()))
                .thenReturn(new WarrantyVerificationResult(warrantyId, deviceId, "AIR_CONDITIONER", providerId, "Org A"));
        when(providerGrpcClient.verifyOffering(serviceId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setProviderId(providerId.toString())
                        .setName("Bảo hành AC")
                        .setBasePrice(0L)
                        .setActive(true)
                        .setWarrantyEligible(true)
                        .setCategory("AC_CLEANING_MAINTENANCE")
                        .setEstimatedDurationMinutes(60)
                        .setCompatibilityMode("RESTRICTED")
                        .build());

        BookingResponse warrantyBooking = bookingLifecycleService.createBooking(
                "cust-compat-warranty",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceType("AIR_CONDITIONER")
                        .preferredStart(Instant.now().plus(4, ChronoUnit.HOURS))
                        .address("123 Lê Lợi")
                        .notes("Bảo hành")
                        .bookingType("WARRANTY_CLAIM")
                        .warrantyId(warrantyId)
                        .preferredProviderId(providerId)
                        .build()));
        assertThat(warrantyBooking.id()).isNotNull();
    }

    @Test
    void serviceRequestEnforcesAuthoritativeCompatibilityForPaidRequestAndPreservesWarrantyClaim() {
        UUID serviceOfferingId = UUID.randomUUID();
        UUID providerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID deviceId = UUID.randomUUID();

        when(providerGrpcClient.isUserMemberOfProvider(providerId, "cust-req-1")).thenReturn(false);
        when(providerGrpcClient.getServiceCategory("AC_CLEANING_MAINTENANCE"))
                .thenReturn(GetServiceCategoryResponse.newBuilder()
                        .setFound(true).setCode("AC_CLEANING_MAINTENANCE").setActive(true).build());
        when(providerGrpcClient.verifyOffering(serviceOfferingId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceOfferingId.toString())
                        .setProviderId(providerId.toString())
                        .setName("Khảo sát VRV")
                        .setPriceType("QUOTE_REQUIRED")
                        .setInspectionFee(0L)
                        .setInspectionFeePolicy("NO_FEE")
                        .setActive(true)
                        .setWarrantyEligible(true)
                        .setCategory("AC_CLEANING_MAINTENANCE")
                        .setCompatibilityMode("RESTRICTED")
                        .build());
        when(householdVerificationClient.verifyDeviceDetails(eq(deviceId), anyString()))
                .thenReturn(new VerifiedDeviceDetails(
                        deviceId, "WASHING_MACHINE", "LG", "FV1409", "{}"));
        when(providerGrpcClient.checkDeviceCompatibility(
                eq(serviceOfferingId), eq("WASHING_MACHINE"), eq("LG"), eq("FV1409"), anyString()))
                .thenReturn(new CompatibilityCheckResult(
                        "INCOMPATIBLE", List.of("Không hỗ trợ loại thiết bị WASHING_MACHINE."), List.of()));

        assertThatThrownBy(() -> serviceRequestService.createRequest(
                "cust-req-1", "Khách hàng",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR")
                        .serviceCategory("AC_CLEANING_MAINTENANCE")
                        .serviceOfferingId(serviceOfferingId)
                        .priceType("QUOTE_REQUIRED")
                        .requiresOnsiteSurvey(false)
                        .inspectionFee(0L)
                        .deviceId(deviceId)
                        .preferredProviderId(providerId)
                        .serviceAddressId(UUID.randomUUID())
                        .address("123 Lê Lợi")
                        .issueDescription("Khảo sát điều hòa")
                        .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                        .inspectionFeePolicy("NO_FEE")
                        .build()))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo("DEVICE_INCOMPATIBLE"));

        // QUOTE_REQUIRED ServiceRequest with UNKNOWN compatibility is allowed for on-site survey / quotation
        clearInvocations(householdVerificationClient);
        when(providerGrpcClient.checkDeviceCompatibility(
                eq(serviceOfferingId), eq("WASHING_MACHINE"), eq("LG"), eq("FV1409"), anyString()))
                .thenReturn(new CompatibilityCheckResult(
                        "UNKNOWN", List.of("Thiếu thông số công suất"), List.of("cooling_capacity_btu")));

        ServiceRequestResponse unknownQuoteReq = serviceRequestService.createRequest(
                "cust-req-1", "Khách hàng",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR")
                        .serviceCategory("AC_CLEANING_MAINTENANCE")
                        .serviceOfferingId(serviceOfferingId)
                        .priceType("QUOTE_REQUIRED")
                        .requiresOnsiteSurvey(false)
                        .inspectionFee(0L)
                        .deviceId(deviceId)
                        .preferredProviderId(providerId)
                        .serviceAddressId(UUID.randomUUID())
                        .address("123 Lê Lợi")
                        .issueDescription("Khảo sát điều hòa")
                        .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                        .inspectionFeePolicy("NO_FEE")
                        .build());
        assertThat(unknownQuoteReq.id()).isNotNull();
        // Single authoritative Household verification RPC (no duplicate verifyDeviceOrFallback call)
        verify(householdVerificationClient, times(1)).verifyDeviceDetails(eq(deviceId), eq("cust-req-1"));
        verify(householdVerificationClient, never()).verifyDeviceOrFallback(any(), anyString(), any());

        // Provider gRPC system failure / validation error must NOT be treated as allowed UNKNOWN even for QUOTE_REQUIRED
        when(providerGrpcClient.checkDeviceCompatibility(
                eq(serviceOfferingId), eq("WASHING_MACHINE"), eq("LG"), eq("FV1409"), anyString()))
                .thenThrow(Status.INTERNAL.withDescription("DB error").asRuntimeException());
        assertThatThrownBy(() -> serviceRequestService.createRequest(
                "cust-req-err", "Khách hàng",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR")
                        .serviceCategory("AC_CLEANING_MAINTENANCE")
                        .serviceOfferingId(serviceOfferingId)
                        .priceType("QUOTE_REQUIRED")
                        .requiresOnsiteSurvey(false)
                        .inspectionFee(0L)
                        .deviceId(deviceId)
                        .preferredProviderId(providerId)
                        .serviceAddressId(UUID.randomUUID())
                        .address("123 Lê Lợi")
                        .issueDescription("Khảo sát điều hòa")
                        .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                        .inspectionFeePolicy("NO_FEE")
                        .build()))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode())
                        .isEqualTo(BookingErrorCode.SERVICE_NOT_AVAILABLE.name()));

        when(providerGrpcClient.checkDeviceCompatibility(
                eq(serviceOfferingId), eq("WASHING_MACHINE"), eq("LG"), eq("FV1409"), anyString()))
                .thenThrow(Status.INVALID_ARGUMENT.withDescription("Malformed device specs JSON.").asRuntimeException());
        assertThatThrownBy(() -> serviceRequestService.createRequest(
                "cust-req-bad-json", "Khách hàng",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR")
                        .serviceCategory("AC_CLEANING_MAINTENANCE")
                        .serviceOfferingId(serviceOfferingId)
                        .priceType("QUOTE_REQUIRED")
                        .requiresOnsiteSurvey(false)
                        .inspectionFee(0L)
                        .deviceId(deviceId)
                        .preferredProviderId(providerId)
                        .serviceAddressId(UUID.randomUUID())
                        .address("123 Lê Lợi")
                        .issueDescription("Khảo sát điều hòa")
                        .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                        .inspectionFeePolicy("NO_FEE")
                        .build()))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode())
                        .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name()));

        // Category-only diagnostic ServiceRequest without serviceOfferingId remains allowed
        ServiceRequestResponse categoryOnlyReq = serviceRequestService.createRequest(
                "cust-req-cat-only", "Khách hàng khảo sát",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR")
                        .serviceCategory("AC_CLEANING_MAINTENANCE")
                        .priceType("QUOTE_REQUIRED")
                        .requiresOnsiteSurvey(true)
                        .inspectionFee(0L)
                        .deviceId(deviceId)
                        .preferredProviderId(providerId)
                        .address("123 Lê Lợi")
                        .issueDescription("Khảo sát tổng quát chưa chọn gói")
                        .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                        .inspectionFeePolicy("NO_FEE")
                        .build());
        assertThat(categoryOnlyReq.id()).isNotNull();

        // Warranty claim request still succeeds without blocking compatibility check
        UUID warrantyId = UUID.randomUUID();
        when(householdVerificationClient.checkWarrantyStatus(eq(warrantyId), eq("cust-req-2")))
                .thenReturn(new WarrantyCheckStatus(
                        true, false, warrantyId, deviceId, "AIR_CONDITIONER", providerId, "Org A", "ACTIVE"));

        ServiceRequestResponse warrantyReq = serviceRequestService.createRequest(
                "cust-req-2", "Khách hàng BH",
                CreateServiceRequestInput.builder()
                        .requestType("WARRANTY_CLAIM")
                        .serviceCategory("AC_CLEANING_MAINTENANCE")
                        .serviceOfferingId(serviceOfferingId)
                        .priceType("FIXED")
                        .requiresOnsiteSurvey(false)
                        .inspectionFee(0L)
                        .deviceId(deviceId)
                        .warrantyId(warrantyId)
                        .preferredProviderId(providerId)
                        .address("123 Lê Lợi")
                        .issueDescription("Bảo hành máy lạnh")
                        .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                        .inspectionFeePolicy("NO_FEE")
                        .build());
        assertThat(warrantyReq.id()).isNotNull();
        verify(providerGrpcClient, never()).checkDeviceCompatibility(
                eq(serviceOfferingId), eq("AIR_CONDITIONER"), anyString(), anyString(), anyString());
    }

    @Test
    void previewChangeAfterPreviewIdempotencyMediaOwnershipAndCrossOrgIsolationAreEnforced() {
        UUID serviceId = UUID.randomUUID();
        UUID addressId = UUID.randomUUID();
        UUID providerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID otherOrgId = UUID.randomUUID();
        UUID techId = UUID.fromString("44444444-4444-4444-4444-444444444401");
        UUID deviceId = UUID.randomUUID();
        UUID issueMediaId = UUID.randomUUID();
        UUID foreignMediaId = UUID.randomUUID();
        Instant start = Instant.now().plus(4, ChronoUnit.HOURS);

        when(householdVerificationClient.resolveUserAddress(eq(addressId), eq("cust-mvp05")))
                .thenReturn(new ResolvedServiceAddress(
                        addressId, "Khách hàng", "0909123456", "123 Lê Lợi",
                        "26734", "Phường Bến Nghé", "79", "TP. Hồ Chí Minh",
                        "123 Lê Lợi, Phường Bến Nghé, TP. Hồ Chí Minh", 10.77, 106.70));
        when(householdVerificationClient.verifyDeviceDetails(eq(deviceId), anyString()))
                .thenReturn(new VerifiedDeviceDetails(
                        deviceId, "AIR_CONDITIONER", "Daikin", "FTC35", "{\"cooling_capacity_btu\":12000}"));
        when(providerGrpcClient.previewOfferingAvailability(
                eq(serviceId), eq("79"), eq("26734"), eq(start), any(), anyString(), anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(new AvailabilityPreviewResult(
                        "AVAILABLE", List.of(), List.of(), List.of(),
                        60, "FIXED", 280_000L, 0L, "NO_FEE", "COMPATIBLE", "RESTRICTED"));

        // 1. Preview succeeds without mutating booking state
        var preview = availabilityPreviewService.preview(
                "cust-mvp05", new AvailabilityPreviewRequest(serviceId, addressId, deviceId, null, start, null));
        assertThat(preview.status()).isEqualTo("AVAILABLE");

        // 2. Offering compatibility changes after preview -> final createBooking still rejects (never trusts preview)
        when(providerGrpcClient.verifyOffering(serviceId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setProviderId(providerId.toString())
                        .setName("Vệ sinh AC")
                        .setBasePrice(280_000L)
                        .setActive(true)
                        .setCategory("AC_CLEANING_MAINTENANCE")
                        .setEstimatedDurationMinutes(60)
                        .setCompatibilityMode("RESTRICTED")
                        .build());
        when(providerGrpcClient.checkDeviceCompatibility(
                eq(serviceId), eq("AIR_CONDITIONER"), eq("Daikin"), eq("FTC35"), anyString()))
                .thenReturn(new CompatibilityCheckResult(
                        "INCOMPATIBLE", List.of("Cấu hình tương thích đã thay đổi."), List.of()));

        CreateBookingRequest bookingReq = MarketplaceBookingTestFixtures.withSavedAddress(new CreateBookingRequest(
                serviceId, deviceId, "AIR_CONDITIONER", start, null, "123 Lê Lợi", "Máy chảy nước",
                "STANDARD", null, null, null, null, null, "REPAIR", List.of(issueMediaId)));

        assertThatThrownBy(() -> bookingLifecycleService.createBooking("cust-mvp05", bookingReq))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo("DEVICE_INCOMPATIBLE"));

        // 2b. Client-supplied deviceType without deviceId is NOT trusted on restricted offerings
        when(providerGrpcClient.checkDeviceCompatibility(
                eq(serviceId), eq(""), eq(""), eq(""), eq("")))
                .thenReturn(new CompatibilityCheckResult(
                        "UNKNOWN", List.of("Thiếu thông số thiết bị xác thực."), List.of()));
        assertThatThrownBy(() -> bookingLifecycleService.createBooking(
                "cust-mvp05",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceType("AIR_CONDITIONER")
                        .preferredStart(start)
                        .address("123 Lê Lợi")
                        .notes("Không chọn thiết bị")
                        .build())))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo("DEVICE_COMPATIBILITY_UNKNOWN"));

        // 3. Compatible booking with Idempotency-Key deduplicates retry and attaches private issue media
        when(providerGrpcClient.checkDeviceCompatibility(
                eq(serviceId), eq("AIR_CONDITIONER"), eq("Daikin"), eq("FTC35"), anyString()))
                .thenReturn(new CompatibilityCheckResult("COMPATIBLE", List.of(), List.of()));
        when(providerGrpcClient.allocateTechnician(
                any(), anyString(), any(), eq(serviceId), anyString(), any(), any(), any(), anyBoolean(), ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setProviderId(providerId.toString())
                        .setTechnicianId(techId.toString())
                        .setTechnicianProfileId("tech-assigned-1")
                        .setTechnicianName("KTV Minh")
                        .build());
        when(workEvidenceStorage.createSignedUrlForMedia(issueMediaId, null, null, 300))
                .thenReturn("https://signed.local/private/" + issueMediaId);

        String idemKey = "idem-mvp05-" + UUID.randomUUID();
        BookingResponse first = idempotencyService.execute(
                "cust-mvp05", "POST:/api/v1/bookings", idemKey, bookingReq.toString(),
                () -> bookingLifecycleService.createBooking("cust-mvp05", bookingReq));
        BookingResponse retry = idempotencyService.execute(
                "cust-mvp05", "POST:/api/v1/bookings", idemKey, bookingReq.toString(),
                () -> bookingLifecycleService.createBooking("cust-mvp05", bookingReq));
        assertThat(retry.id()).isEqualTo(first.id());
        assertThat(first.issueMediaIds()).containsExactly(issueMediaId);

        // 4. Private issue media read authorization: Customer, Assigned Org, Assigned Tech allowed; Cross-Org & IDOR rejected
        ActorContext customerActor = new ActorContext(
                "cust-mvp05", AccessMode.PERSONAL, null, Set.of(RbacConstants.ROLE_CUSTOMER), Set.of(), Set.of(), Set.of());
        ActorContext assignedOrgActor = new ActorContext(
                "org-owner-1", AccessMode.ORGANIZATION, providerId, Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(), Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_BOOKING_READ));
        ActorContext assignedTechActor = new ActorContext(
                "tech-assigned-1", AccessMode.PERSONAL, null, Set.of(RbacConstants.ROLE_TECHNICIAN), Set.of(), Set.of(), Set.of());
        ActorContext otherOrgActor = new ActorContext(
                "other-org-owner", AccessMode.ORGANIZATION, otherOrgId, Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(), Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_BOOKING_READ));

        IssueMediaUrlResponse custUrl = bookingLifecycleService.resolveIssueMediaUrl(first.id(), issueMediaId, customerActor);
        IssueMediaUrlResponse orgUrl = bookingLifecycleService.resolveIssueMediaUrl(first.id(), issueMediaId, assignedOrgActor);
        IssueMediaUrlResponse techUrl = bookingLifecycleService.resolveIssueMediaUrl(first.id(), issueMediaId, assignedTechActor);
        assertThat(custUrl.url()).contains(issueMediaId.toString());
        assertThat(orgUrl.url()).isEqualTo(custUrl.url());
        assertThat(techUrl.url()).isEqualTo(custUrl.url());

        assertThatThrownBy(() -> bookingLifecycleService.resolveIssueMediaUrl(first.id(), issueMediaId, otherOrgActor))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode())
                        .isEqualTo(BookingErrorCode.BOOKING_NOT_FOUND.name()));
        assertThatThrownBy(() -> bookingLifecycleService.resolveIssueMediaUrl(first.id(), foreignMediaId, customerActor))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode())
                        .isEqualTo(CommonErrorCode.RESOURCE_NOT_FOUND.name()));
    }
}
