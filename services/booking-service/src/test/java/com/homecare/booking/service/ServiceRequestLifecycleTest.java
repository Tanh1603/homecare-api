package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.HouseholdVerificationClient.ResolvedServiceAddress;
import com.homecare.booking.client.HouseholdVerificationClient.WarrantyCheckStatus;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.WorkUpdateEntity;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.booking.repository.ServiceRequestRepository;
import com.homecare.booking.repository.WorkUpdateRepository;
import com.homecare.booking.service.QuotationService.AcceptQuotationInput;
import com.homecare.booking.dto.BookingDtos.CreateWorkUpdateRequest;
import com.homecare.common.web.EtagSupport;
import com.homecare.provider.v1.GetServiceCategoryResponse;
import com.homecare.provider.v1.VerifyOfferingResponse;
import com.homecare.booking.service.QuotationService.CreateQuotationInput;
import com.homecare.booking.service.QuotationService.QuotationItemInput;
import com.homecare.booking.service.QuotationService.QuotationResponse;
import com.homecare.booking.service.ServiceRequestService.CreateServiceRequestInput;
import com.homecare.booking.service.ServiceRequestService.SelectFallbackProviderInput;
import com.homecare.booking.service.ServiceRequestService.ServiceRequestResponse;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;

@SpringBootTest
@ActiveProfiles("test")
class ServiceRequestLifecycleTest {
    private static final UUID TEST_SERVICE_ADDRESS_ID = UUID.fromString("00000000-0000-0000-0000-000000000079");

    @Autowired
    private BookingLifecycleService bookingLifecycleService;

    @Autowired
    private ServiceRequestService serviceRequestService;

    @Autowired
    private QuotationService quotationService;

    @Autowired
    private BookingPaymentService bookingPaymentService;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private ServiceRequestRepository serviceRequestRepository;
    @Autowired
    private WorkUpdateRepository workUpdateRepository;

    @MockitoBean
    private HouseholdVerificationClient householdClient;

    @MockitoBean
    private ProviderGrpcClientAdapter providerGrpcClient;

    private ServiceRequestResponse createRequestWithSavedAddress(
            String requesterProfileId,
            String requesterName,
            CreateServiceRequestInput input) {
        boolean isWarranty = "WARRANTY_CLAIM".equalsIgnoreCase(input.requestType()) || input.warrantyId() != null;
        if (isWarranty || input.serviceAddressId() != null) {
            return serviceRequestService.createRequest(requesterProfileId, requesterName, input);
        }

        when(householdClient.resolveUserAddress(TEST_SERVICE_ADDRESS_ID, requesterProfileId))
                .thenReturn(new ResolvedServiceAddress(
                        TEST_SERVICE_ADDRESS_ID,
                        requesterName,
                        "0900000000",
                        "10 Hai Ba Trung",
                        "26734",
                        "Phường Tân Định",
                        "79",
                        "Thành phố Hồ Chí Minh",
                        "10 Hai Bà Trưng, Phường Tân Định, Thành phố Hồ Chí Minh",
                        10.78,
                        106.69));
        if (input.serviceOfferingId() != null) {
            when(providerGrpcClient.verifyOffering(any(UUID.class), anyString(), anyString()))
                    .thenAnswer(invocation -> {
                        VerifyOfferingResponse response = providerGrpcClient.verifyOffering(invocation.getArgument(0));
                        return response == null ? null : response.toBuilder()
                                .setCoverageChecked(true)
                                .setCoverageMatched(true)
                                .build();
                    });
        }

        CreateServiceRequestInput addressed = new CreateServiceRequestInput(
                input.requestType(), input.serviceCategory(), input.serviceOfferingId(), input.priceType(),
                input.requiresOnsiteSurvey(), input.inspectionFee(), input.deviceId(), input.orderLineId(),
                input.warrantyId(), input.preferredProviderId(), TEST_SERVICE_ADDRESS_ID, input.address(),
                input.issueDescription(), input.preferredStart(), input.preferredEnd(), input.inspectionFeePolicy(),
                input.issueMediaIds());
        return serviceRequestService.createRequest(requesterProfileId, requesterName, addressed);
    }

    @Test
    void fixedBookingUsesCatalogPriceAtRequestTime() {
        UUID provider = UUID.randomUUID();
        UUID offering = UUID.randomUUID();
        when(providerGrpcClient.verifyOffering(offering)).thenReturn(com.homecare.provider.v1.VerifyOfferingResponse
                .newBuilder().setActive(true).setProviderId(provider.toString()).setPriceType("FIXED")
                .setBasePrice(225_000L).build());
        var request = createRequestWithSavedAddress("fixed-customer", "Khách hàng",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(offering)
                        .priceType("FIXED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(provider).address("Địa chỉ").issueDescription("Sửa máy lạnh").build());
        assertThat(request.agreedFixedPrice()).isEqualTo(225_000L);
        assertThatThrownBy(() -> serviceRequestService.providerAccept(orgActor("admin", provider), request.id(), 300_000L))
                .isInstanceOf(DomainException.class).extracting("errorCode").isEqualTo("CONFLICT");
        var accepted = serviceRequestService.providerAccept(orgActor("admin", provider), request.id(), 0);
        assertThat(accepted.diagnosticBookingId()).isNull();
        assertThat(accepted.acceptedQuotationId()).isNull();
        assertThat(accepted.payments().expected()).isEqualTo(225_000L);
        assertThat(accepted.payments().outstanding()).isEqualTo(225_000L);
    }

    @Test
    void offeringSpecificServiceRequestRequiresSavedAddress() {
        UUID provider = UUID.randomUUID();
        UUID offering = UUID.randomUUID();
        when(providerGrpcClient.verifyOffering(offering)).thenReturn(
                VerifyOfferingResponse.newBuilder()
                        .setActive(true)
                        .setProviderId(provider.toString())
                        .setPriceType("FIXED")
                        .setBasePrice(225_000L)
                        .build());
        long before = serviceRequestRepository.count();

        assertThatThrownBy(() -> serviceRequestService.createRequest("fixed-customer", "Khách hàng",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(offering)
                        .priceType("FIXED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(provider).address("Địa chỉ chuỗi").issueDescription("Sửa máy lạnh").build()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");

        assertThat(serviceRequestRepository.count()).isEqualTo(before);
    }

    @Test
    void categoryOnlyDiagnosticRequestKeepsLegacyAddressPolicy() {
        ServiceRequestResponse request = serviceRequestService.createRequest(
                "diagnostic-customer", "Khách hàng",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC")
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(true).inspectionFee(0L)
                        .preferredProviderId(UUID.randomUUID()).address("Địa chỉ chuỗi").issueDescription("Cần khảo sát").build());

        assertThat(request.serviceOfferingId()).isNull();
        assertThat(request.serviceAddressId()).isNull();
        assertThat(request.address()).isEqualTo("Địa chỉ chuỗi");
    }

    @Test
    void offeringSpecificServiceRequestRejectsSavedAddressWithoutCanonicalCodes() {
        UUID provider = UUID.randomUUID();
        UUID offering = UUID.randomUUID();
        UUID addressId = UUID.randomUUID();
        when(householdClient.resolveUserAddress(addressId, "fixed-customer"))
                .thenReturn(new ResolvedServiceAddress(
                        addressId, "Khách hàng", "0900000000", "10 Hai Ba Trung", "",
                        "Phường Tân Định", "", "Thành phố Hồ Chí Minh", "Địa chỉ", null, null));
        long before = serviceRequestRepository.count();

        assertThatThrownBy(() -> serviceRequestService.createRequest("fixed-customer", "Khách hàng",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(offering)
                        .priceType("FIXED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(provider).serviceAddressId(addressId)
                        .address("Địa chỉ").issueDescription("Sửa máy lạnh").build()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");

        assertThat(serviceRequestRepository.count()).isEqualTo(before);
    }

    @Test
    void offeringSpecificServiceRequestRejectsAddressOutsideCoverage() {
        UUID provider = UUID.randomUUID();
        UUID offering = UUID.randomUUID();
        UUID addressId = UUID.randomUUID();
        when(householdClient.resolveUserAddress(addressId, "coverage-customer"))
                .thenReturn(new ResolvedServiceAddress(
                        addressId, "Khách hàng", "0900000000", "10 Hai Ba Trung", "26734",
                        "Phường Tân Định", "79", "Thành phố Hồ Chí Minh", "Địa chỉ", 10.78, 106.69));
        when(providerGrpcClient.verifyOffering(offering, "79", "26734"))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setActive(true)
                        .setProviderId(provider.toString())
                        .setPriceType("FIXED")
                        .setCoverageChecked(true)
                        .setCoverageMatched(false)
                        .build());
        long before = serviceRequestRepository.count();

        assertThatThrownBy(() -> serviceRequestService.createRequest("coverage-customer", "Khách hàng",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(offering)
                        .priceType("FIXED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(provider).serviceAddressId(addressId)
                        .address("Địa chỉ").issueDescription("Sửa máy lạnh").build()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("OUTSIDE_COVERAGE");

        assertThat(serviceRequestRepository.count()).isEqualTo(before);
    }

    @Test
    void offeringSpecificServiceRequestFailsClosedWhenCoverageWasNotChecked() {
        UUID provider = UUID.randomUUID();
        UUID offering = UUID.randomUUID();
        UUID addressId = UUID.randomUUID();
        when(householdClient.resolveUserAddress(addressId, "coverage-unchecked-customer"))
                .thenReturn(new ResolvedServiceAddress(
                        addressId, "Khách hàng", "0900000000", "10 Hai Ba Trung", "26734",
                        "Phường Tân Định", "79", "Thành phố Hồ Chí Minh", "Địa chỉ", 10.78, 106.69));
        when(providerGrpcClient.verifyOffering(offering, "79", "26734"))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setActive(true)
                        .setProviderId(provider.toString())
                        .setPriceType("FIXED")
                        .setCoverageMatched(true)
                        .build());
        long before = serviceRequestRepository.count();

        assertThatThrownBy(() -> serviceRequestService.createRequest("coverage-unchecked-customer", "Khách hàng",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(offering)
                        .priceType("FIXED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(provider).serviceAddressId(addressId)
                        .address("Địa chỉ").issueDescription("Sửa máy lạnh").build()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("SERVICE_NOT_AVAILABLE");

        assertThat(serviceRequestRepository.count()).isEqualTo(before);
    }

    @Test
    void fallbackOfferingIsRecheckedAgainstSavedAddressCoverage() {
        String customer = "fallback-coverage-customer";
        UUID originalProvider = UUID.randomUUID();
        UUID fallbackProvider = UUID.randomUUID();
        UUID originalOffering = UUID.randomUUID();
        UUID fallbackOffering = UUID.randomUUID();
        when(providerGrpcClient.verifyOffering(originalOffering)).thenReturn(VerifyOfferingResponse.newBuilder()
                .setActive(true)
                .setProviderId(originalProvider.toString())
                .setPriceType("FIXED")
                .setBasePrice(200_000L)
                .build());
        ServiceRequestResponse request = createRequestWithSavedAddress(customer, "Khách hàng",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(originalOffering)
                        .priceType("FIXED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(originalProvider).address("Địa chỉ").issueDescription("Sửa máy lạnh").build());
        serviceRequestService.providerReject(orgActor("original-provider", originalProvider), request.id(), "Hết thợ");
        doReturn(VerifyOfferingResponse.newBuilder()
                .setActive(true)
                .setProviderId(fallbackProvider.toString())
                .setPriceType("FIXED")
                .setBasePrice(225_000L)
                .setCoverageChecked(true)
                .setCoverageMatched(false)
                .build())
                .when(providerGrpcClient).verifyOffering(fallbackOffering, "79", "26734");

        assertThatThrownBy(() -> serviceRequestService.customerSelectFallbackProvider(
                customer, request.id(),
                SelectFallbackProviderInput.builder()
                        .providerId(fallbackProvider).serviceOfferingId(fallbackOffering)
                        .priceType("FIXED").requiresOnsiteSurvey(false).inspectionFee(0L).build()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("OUTSIDE_COVERAGE");
    }

    @Test
    void replacementRequestPersistsOrderLineOnRequestAndLinkedBooking() {
        UUID deviceId = UUID.randomUUID();
        UUID orderLineId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID offeringId = UUID.randomUUID();

        when(householdClient.verifyDeviceOrFallback(deviceId, "replacement-customer", "AC"))
                .thenReturn("AC");
        when(providerGrpcClient.verifyOffering(offeringId)).thenReturn(
                com.homecare.provider.v1.VerifyOfferingResponse.newBuilder()
                        .setActive(true)
                        .setProviderId(providerId.toString())
                        .setPriceType("FIXED")
                        .setBasePrice(250_000L)
                        .setInspectionFeePolicy("NO_FEE")
                        .build());

        ServiceRequestResponse request = createRequestWithSavedAddress(
                "replacement-customer",
                "Replacement Customer",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(offeringId)
                        .priceType("FIXED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .deviceId(deviceId).orderLineId(orderLineId).preferredProviderId(providerId)
                        .address("1 Replacement Street").issueDescription("Replace incompatible part").build());

        var savedRequest = serviceRequestRepository.findById(request.id()).orElseThrow();
        assertThat(savedRequest.getOrderLineId()).isEqualTo(orderLineId);

        BookingEntity booking = serviceRequestService.createLinkedBooking(
                savedRequest, providerId, com.homecare.booking.entity.BookingPurpose.REPLACEMENT,
                250_000L, Instant.now());
        BookingEntity savedBooking = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(savedBooking.getOrderLineId()).isEqualTo(orderLineId);
        assertThat(savedBooking.getDeviceId()).isEqualTo(deviceId);
    }

    @Test
    void onsiteQuotationRequiresRecordedSurveyAndSeparateRepairAppointment() {
        String customer = "cust-sr-1";
        UUID providerId = UUID.randomUUID();
        UUID highFeeOfferingId = UUID.randomUUID();
        UUID offeringId = UUID.randomUUID();
        when(providerGrpcClient.verifyOffering(highFeeOfferingId)).thenReturn(
                com.homecare.provider.v1.VerifyOfferingResponse.newBuilder()
                        .setActive(true)
                        .setProviderId(providerId.toString())
                        .setPriceType("QUOTE_REQUIRED")
                        .setInspectionFee(600_000L)
                        .setInspectionFeePolicy("CREDIT_FULL")
                        .build());
        when(providerGrpcClient.verifyOffering(offeringId)).thenReturn(
                com.homecare.provider.v1.VerifyOfferingResponse.newBuilder()
                        .setActive(true)
                        .setProviderId(providerId.toString())
                        .setPriceType("QUOTE_REQUIRED")
                        .setInspectionFee(150_000L)
                        .setInspectionFeePolicy("NON_CREDITABLE")
                        .build());

        // 1. High inspectionFee (> 500,000 VND) allowed with soft warning flag (D-04 / D-22)
        ServiceRequestResponse highFeeReq = createRequestWithSavedAddress(
                customer,
                "Nguyễn Văn A",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("PLUMBING").serviceOfferingId(highFeeOfferingId)
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(true).inspectionFee(600_000L)
                        .preferredProviderId(providerId).address("12 Lê Lợi, Phường Bến Nghé, TP. Hồ Chí Minh")
                        .issueDescription("Rò ống nước âm tường").build());
        assertThat(highFeeReq.inspectionFeeWarningFlag()).isTrue();

        // 2. Service-only QUOTE_REQUIRED with onsite survey (150,000 VND) and no deviceId
        ServiceRequestResponse created = createRequestWithSavedAddress(
                customer,
                "Nguyễn Văn A",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("PLUMBING").serviceOfferingId(offeringId)
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(true).inspectionFee(150_000L)
                        .preferredProviderId(providerId).address("12 Lê Lợi, Phường Bến Nghé, TP. Hồ Chí Minh")
                        .issueDescription("Rò ống nước âm tường").build());
        assertThat(created.status()).isEqualTo("AWAITING_PROVIDER");
        assertThat(created.repairBookingId()).isNull();

        ActorContext providerActor = orgActor("provider-staff", providerId);
        ServiceRequestResponse acceptedByProvider = serviceRequestService.providerAccept(providerActor, created.id(), 0L);
        assertThat(acceptedByProvider.status()).isEqualTo("DIAGNOSTIC_BOOKED");
        assertThat(acceptedByProvider.diagnosticBookingId()).isNotNull();
        assertThat(acceptedByProvider.repairBookingId()).isNull();

        BookingEntity diagnosticBooking = bookingRepository.findById(acceptedByProvider.diagnosticBookingId()).orElseThrow();
        assertThat(diagnosticBooking.getRequesterName()).isEqualTo("Nguyễn Văn A");
        assertThat(diagnosticBooking.getPurpose()).isEqualTo("DIAGNOSTIC");
        assertThat(diagnosticBooking.getAllocationStatus()).isEqualTo("UNALLOCATED");
        assertThat(diagnosticBooking.getQuotedPrice()).isEqualTo(150_000L);

        assertThatThrownBy(() -> quotationService.issueQuotation(providerActor, created.id(),
                CreateQuotationInput.builder()
                        .items(List.of(new QuotationItemInput("LABOR", "Khảo sát", 1, 300_000L)))
                        .validUntil(Instant.now().plus(2, ChronoUnit.DAYS))
                        .applyInspectionFeeCredit(true).build()))
                .isInstanceOf(DomainException.class).extracting("errorCode")
                .isEqualTo("ONSITE_SURVEY_REQUIRED");

        diagnosticBooking.setStatus("ASSIGNED");
        diagnosticBooking.setAssignedTechnicianProfileId("survey-tech");
        var assigned = bookingRepository.saveAndFlush(diagnosticBooking);
        var technician = new ActorContext("survey-tech", AccessMode.PERSONAL, null,
                Set.of("TECHNICIAN"), Set.of(), Set.of(), Set.of());
        var arrived = bookingLifecycleService.appendWorkUpdate(technician, assigned.getId(),
                EtagSupport.format(assigned.getVersion()), new CreateWorkUpdateRequest("ARRIVED", null));
        var completed = bookingLifecycleService.appendWorkUpdate(technician, assigned.getId(),
                EtagSupport.format(arrived.version()),
                new CreateWorkUpdateRequest("DIAGNOSED", "Xác định vị trí rò ống."));
        assertThat(completed.status()).isEqualTo("COMPLETED");
        assertThat(serviceRequestRepository.findById(created.id()).orElseThrow().getStatus())
                .isEqualTo("AWAITING_QUOTATION");

        // Issue Quotation v1, then supersede with v2
        QuotationResponse q1 = quotationService.issueQuotation(
                providerActor,
                created.id(),
                CreateQuotationInput.builder()
                        .items(List.of(new QuotationItemInput("LABOR", "Đục tường dò ống", 1, 300_000L)))
                        .validUntil(Instant.now().plus(2, ChronoUnit.DAYS))
                        .applyInspectionFeeCredit(true).build());
        assertThat(q1.version()).isEqualTo(1);

        assertThat(q1.inspectionFeePaid()).isZero();
        assertThat(q1.inspectionFeeCredit()).isZero();
        var request = serviceRequestRepository.findById(created.id()).orElseThrow();
        request.setInspectionFeePolicy("CREDIT_FULL");
        serviceRequestRepository.saveAndFlush(request);

        var cashier = new ActorContext("cashier", AccessMode.ORGANIZATION, providerId,
                Set.of(), Set.of(), Set.of("ORG_OWNER"), Set.of("booking:dispatch"));
        var confirmed = new BookingPaymentService.RecordPayment(UUID.randomUUID(), 50_000L,
                BookingPaymentService.Method.CASH, null, null);
        assertThatThrownBy(() -> bookingPaymentService.record(technician, diagnosticBooking.getId(), confirmed))
                .isInstanceOf(DomainException.class).extracting("errorCode").isEqualTo("RESOURCE_FORBIDDEN");
        var payment = bookingPaymentService.record(cashier, diagnosticBooking.getId(), confirmed);
        assertThat(payment.collected()).isEqualTo(50_000L);
        assertThat(payment.outstanding()).isEqualTo(100_000L);
        assertThat(bookingPaymentService.record(cashier, diagnosticBooking.getId(), confirmed).entries()).hasSize(1);
        assertThat(bookingPaymentService.get(technician, diagnosticBooking.getId()).canRecord()).isFalse();
        assertThatThrownBy(() -> quotationService.acceptQuotation(customer, created.id(), q1.id(), new AcceptQuotationInput(1)))
                .isInstanceOf(DomainException.class).extracting("errorCode").isEqualTo("INSPECTION_PAYMENT_UNVERIFIED");

        assertThatThrownBy(() -> quotationService.issueQuotation(providerActor, created.id(),
                CreateQuotationInput.builder()
                        .items(List.of(new QuotationItemInput("LABOR", "Lắp đặt", 1, 0L)))
                        .validUntil(Instant.now().plus(2, ChronoUnit.DAYS))
                        .applyInspectionFeeCredit(true).supersedeReason("Cập nhật phạm vi").build()))
                .isInstanceOf(DomainException.class).extracting("errorCode").isEqualTo("VALIDATION_FAILED");

        QuotationResponse q2 = quotationService.issueQuotation(
                providerActor,
                created.id(),
                CreateQuotationInput.builder()
                        .items(List.of(
                                new QuotationItemInput("LABOR", "Thay đoạn ống", 1, 400_000L),
                                new QuotationItemInput("MATERIAL", "Ống PPR", 2, 50_000L)))
                        .validUntil(Instant.now().plus(2, ChronoUnit.DAYS))
                        .applyInspectionFeeCredit(true)
                        .supersedeReason("Cập nhật vật tư ống PPR")
                        .build());
        assertThat(q2.version()).isEqualTo(2);
        assertThat(q2.itemsTotal()).isEqualTo(500_000L);
        assertThat(q2.inspectionFeePaid()).isEqualTo(50_000L);
        assertThat(q2.inspectionFeeCredit()).isEqualTo(50_000L);
        assertThat(q2.totalDueAfterCredit()).isEqualTo(450_000L);

        // Accepting superseded v1 fails with CONFLICT
        assertThatThrownBy(() -> quotationService.acceptQuotation(
                customer, created.id(), q1.id(), new AcceptQuotationInput(1)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");

        assertThatThrownBy(() -> quotationService.acceptQuotation(
                customer, created.id(), q2.id(), new AcceptQuotationInput(2)))
                .isInstanceOf(DomainException.class).extracting("errorCode")
                .isEqualTo("REPAIR_APPOINTMENT_REQUIRED");
        Instant repairStart = diagnosticBooking.getPreferredEnd().plus(1, ChronoUnit.DAYS);
        Instant repairEnd = repairStart.plus(1, ChronoUnit.HOURS);
        assertThatThrownBy(() -> quotationService.acceptQuotation(customer, created.id(), q2.id(),
                new AcceptQuotationInput(2, diagnosticBooking.getPreferredStart(), diagnosticBooking.getPreferredEnd())))
                .isInstanceOf(DomainException.class).extracting("errorCode")
                .isEqualTo("REPAIR_APPOINTMENT_REQUIRED");
        QuotationResponse acceptedQ2 = quotationService.acceptQuotation(
                customer, created.id(), q2.id(), new AcceptQuotationInput(2, repairStart, repairEnd));
        assertThat(acceptedQ2.status()).isEqualTo("ACCEPTED");
        assertThat(acceptedQ2.repairBookingId()).isNotNull();

        BookingEntity repairBooking = bookingRepository.findById(acceptedQ2.repairBookingId()).orElseThrow();
        assertThat(repairBooking.getRequesterName()).isEqualTo("Nguyễn Văn A");
        assertThat(repairBooking.getAddress()).isEqualTo(diagnosticBooking.getAddress());
        assertThat(repairBooking.getPurpose()).isEqualTo("REPAIR");
        assertThat(repairBooking.getAllocationStatus()).isEqualTo("UNALLOCATED");
        assertThat(repairBooking.getQuotedPrice()).isEqualTo(450_000L);
        assertThat(repairBooking.getPreferredStart()).isEqualTo(repairStart);
        assertThat(repairBooking.getPreferredEnd()).isEqualTo(repairEnd);

        bookingPaymentService.record(cashier, repairBooking.getId(),
                new BookingPaymentService.RecordPayment(UUID.randomUUID(), 100_000L,
                        BookingPaymentService.Method.BANK_TRANSFER, "REPAIR-TEST", null));
        var customerActor = new ActorContext(customer, AccessMode.PERSONAL, null, Set.of("CUSTOMER"),
                Set.of(), Set.of(), Set.of());
        var journey = serviceRequestService.getRequest(customerActor, created.id()).payments();
        assertThat(journey.expected()).isEqualTo(600_000L);
        assertThat(journey.collected()).isEqualTo(150_000L);
        assertThat(journey.outstanding()).isEqualTo(450_000L);

        // Second accept fails with CONFLICT
        assertThatThrownBy(() -> quotationService.acceptQuotation(
                customer, created.id(), q2.id(), new AcceptQuotationInput(2)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");
    }

    @Test
    void enforcesSixWarrantyFallbackRulesAndPaidRepairConsentForExpiredWarranty() {
        String customer = "cust-warranty-sr";
        UUID warrantyId = UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();
        UUID originalOrgId = UUID.randomUUID();
        UUID fallbackOrgId = UUID.randomUUID();

        // Active warranty -> Rule 1: only originalOrgId sees and can accept it
        when(householdClient.checkWarrantyStatus(warrantyId, customer))
                .thenReturn(new WarrantyCheckStatus(
                        true, false, warrantyId, deviceId, "AC", originalOrgId, "Original Store", "ACTIVE"));

        ServiceRequestResponse warrantyReq = createRequestWithSavedAddress(
                customer,
                "Trần Thị B",
                CreateServiceRequestInput.builder()
                        .requestType("WARRANTY_CLAIM").serviceCategory("AC")
                        .priceType("FIXED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .deviceId(deviceId).warrantyId(warrantyId)
                        .address("45 Nguyễn Huệ, TP. Hồ Chí Minh").issueDescription("Máy lạnh không mát").build());
        assertThat(warrantyReq.status()).isEqualTo("AWAITING_PROVIDER");
        assertThat(warrantyReq.assignedProviderId()).isEqualTo(originalOrgId);

        // Stranger org cannot see or accept it
        ActorContext strangerOrg = orgActor("stranger", fallbackOrgId);
        assertThat(serviceRequestService.listRequests(strangerOrg, 1, 20).items()).isEmpty();
        assertThatThrownBy(() -> serviceRequestService.providerAccept(strangerOrg, warrantyReq.id(), 0L))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");

        // Rule 2, 3, 5: Original provider rejects -> notifies customer, awaits customer fallback selection (no auto-transfer)
        ActorContext originalOrg = orgActor("orig-staff", originalOrgId);
        ServiceRequestResponse fallbackPending = serviceRequestService.triggerWarrantyFallback(
                originalOrg, warrantyReq.id(), "NO_TECHNICIAN_AVAILABLE");
        assertThat(fallbackPending.status()).isEqualTo("AWAITING_WARRANTY_FALLBACK_CONSENT");
        assertThat(fallbackPending.fallbackReason()).isEqualTo("NO_TECHNICIAN_AVAILABLE");
        assertThat(fallbackPending.repairBookingId()).isNull();

        // Rule 4: Customer chooses fallbackOrgId
        ServiceRequestResponse rerouted = serviceRequestService.customerSelectFallbackProvider(
                customer,
                warrantyReq.id(),
                SelectFallbackProviderInput.builder()
                        .providerId(fallbackOrgId).priceType("FIXED")
                        .requiresOnsiteSurvey(false).inspectionFee(0L).build());
        assertThat(rerouted.status()).isEqualTo("AWAITING_PROVIDER");
        assertThat(rerouted.assignedProviderId()).isEqualTo(fallbackOrgId);

        ServiceRequestResponse acceptedFallback = serviceRequestService.providerAccept(strangerOrg, warrantyReq.id(), 0L);
        assertThat(acceptedFallback.status()).isEqualTo("BOOKED");
        assertThat(acceptedFallback.repairBookingId()).isNotNull();

        // Rule 6: Expired warranty -> AWAITING_PAID_REPAIR_CONSENT (not free warranty, not silent paid booking)
        UUID expiredWarrantyId = UUID.randomUUID();
        when(householdClient.checkWarrantyStatus(expiredWarrantyId, customer))
                .thenReturn(new WarrantyCheckStatus(
                        false, true, expiredWarrantyId, deviceId, "AC", originalOrgId, "Original Store", "EXPIRED"));

        ServiceRequestResponse expiredReq = createRequestWithSavedAddress(
                customer,
                "Trần Thị B",
                CreateServiceRequestInput.builder()
                        .requestType("WARRANTY_CLAIM").serviceCategory("AC")
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(true).inspectionFee(100_000L)
                        .deviceId(deviceId).warrantyId(expiredWarrantyId)
                        .address("45 Nguyễn Huệ, TP. Hồ Chí Minh").issueDescription("Hết hạn bảo hành").build());
        assertThat(expiredReq.status()).isEqualTo("AWAITING_PAID_REPAIR_CONSENT");
        assertThat(expiredReq.assignedProviderId()).isNull();

        ServiceRequestResponse consentedPaid = serviceRequestService.customerSelectFallbackProvider(
                customer,
                expiredReq.id(),
                SelectFallbackProviderInput.builder()
                        .providerId(fallbackOrgId).priceType("QUOTE_REQUIRED")
                        .requiresOnsiteSurvey(true).inspectionFee(100_000L).build());
        assertThat(consentedPaid.requestType()).isEqualTo("PAID_REPAIR");
        assertThat(consentedPaid.status()).isEqualTo("AWAITING_PROVIDER");
    }

    @Test
    void rejectsPersonalSelfBookingForOwnOrganization() {
        UUID providerId = UUID.randomUUID();
        String memberUserId = "org-member-user";
        when(providerGrpcClient.isUserMemberOfProvider(providerId, memberUserId)).thenReturn(true);

        assertThatThrownBy(() -> createRequestWithSavedAddress(
                memberUserId,
                "Member User",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC")
                        .priceType("FIXED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(providerId).address("12 Lê Lợi, TP. Hồ Chí Minh")
                        .issueDescription("Tự đặt dịch vụ cho tổ chức của mình").build()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("OPERATION_FORBIDDEN");
    }

    @Test
    void enforcesAuthoritativeOfferingInspectionFeeAndSyncsDiagnosticCancellation() {
        String customer = "cust-sync-" + UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID offeringId = UUID.randomUUID();
        UUID fallbackProviderId = UUID.randomUUID();
        UUID fallbackOfferingId = UUID.randomUUID();

        when(providerGrpcClient.verifyOffering(offeringId)).thenReturn(
                com.homecare.provider.v1.VerifyOfferingResponse.newBuilder()
                        .setActive(true)
                        .setProviderId(providerId.toString())
                        .setPriceType("QUOTE_REQUIRED")
                        .setInspectionFee(180_000L)
                        .setInspectionFeePolicy("CREDIT_FULL")
                        .build());
        when(providerGrpcClient.verifyOffering(fallbackOfferingId)).thenReturn(
                com.homecare.provider.v1.VerifyOfferingResponse.newBuilder()
                        .setActive(true)
                        .setProviderId(fallbackProviderId.toString())
                        .setPriceType("QUOTE_REQUIRED")
                        .setInspectionFee(120_000L)
                        .setInspectionFeePolicy("NON_CREDITABLE")
                        .build());

        // Client tries to spoof inspectionFee=0 / NON_CREDITABLE -> backend overrides with offering catalog
        ServiceRequestResponse created = createRequestWithSavedAddress(
                customer,
                "Khách Đồng Bộ",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(offeringId)
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(true).inspectionFee(0L)
                        .preferredProviderId(providerId).address("10 Nguyễn Trãi, TP. HCM")
                        .issueDescription("Hư block lạnh").inspectionFeePolicy("NON_CREDITABLE").build());
        assertThat(created.inspectionFee()).isEqualTo(180_000L);
        assertThat(created.inspectionFeePolicy()).isEqualTo("CREDIT_FULL");

        // 1. Provider accepts -> creates DIAGNOSTIC booking -> Customer cancels ServiceRequest -> cancels DIAGNOSTIC booking
        ServiceRequestResponse booked1 = serviceRequestService.providerAccept(orgActor("p1", providerId), created.id(), 0L);
        assertThat(booked1.status()).isEqualTo("DIAGNOSTIC_BOOKED");
        BookingEntity diag1 = bookingRepository.findById(booked1.diagnosticBookingId()).orElseThrow();
        UUID allocOpId = UUID.randomUUID();
        diag1.setStatus("ASSIGNED");
        diag1.setAllocationStatus("ALLOCATED");
        diag1.setActiveAllocationOperationId(allocOpId);
        bookingRepository.saveAndFlush(diag1);

        ServiceRequestResponse cancelledSr = serviceRequestService.cancelServiceRequest(customer, created.id(), "Đổi ý");
        assertThat(cancelledSr.status()).isEqualTo("CANCELLED");
        BookingEntity diag1After = bookingRepository.findById(diag1.getId()).orElseThrow();
        assertThat(diag1After.getStatus()).isEqualTo("CANCELLED");
        assertThat(diag1After.getAllocationStatus()).isEqualTo("UNALLOCATED");

        // 2. Cancelling ServiceRequest after diagnostic technician arrived/in-progress is blocked
        ServiceRequestResponse created2 = createRequestWithSavedAddress(
                customer,
                "Khách Đồng Bộ 2",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(offeringId)
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(true).inspectionFee(0L)
                        .preferredProviderId(providerId).address("10 Nguyễn Trãi, TP. HCM")
                        .issueDescription("Máy lạnh kêu to").build());
        ServiceRequestResponse booked2 = serviceRequestService.providerAccept(orgActor("p1", providerId), created2.id(), 0L);
        BookingEntity diag2 = bookingRepository.findById(booked2.diagnosticBookingId()).orElseThrow();
        diag2.setStatus("IN_PROGRESS");
        diag2.setArrivedAt(Instant.now());
        bookingRepository.saveAndFlush(diag2);

        assertThatThrownBy(() -> serviceRequestService.cancelServiceRequest(customer, created2.id(), "Hủy muộn"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");

        // 3. Provider cancels diagnostic booking -> ServiceRequest opens AWAITING_ALTERNATIVE -> fallback snapshot overrides client fee
        ServiceRequestResponse created3 = createRequestWithSavedAddress(
                customer,
                "Khách Đồng Bộ 3",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(offeringId)
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(true).inspectionFee(0L)
                        .preferredProviderId(providerId).address("10 Nguyễn Trãi, TP. HCM")
                        .issueDescription("Chảy nước").build());
        ServiceRequestResponse booked3 = serviceRequestService.providerAccept(orgActor("p1", providerId), created3.id(), 0L);
        BookingEntity diag3 = bookingRepository.findById(booked3.diagnosticBookingId()).orElseThrow();
        bookingLifecycleService.cancelBooking(
                new ActorContext("p1", AccessMode.ORGANIZATION, providerId, Set.of(), Set.of(),
                        Set.of("ORG_ADMIN"), Set.of(com.homecare.common.security.RbacConstants.PERM_BOOKING_DISPATCH)),
                diag3.getId(),
                EtagSupport.format(diag3.getVersion()),
                new com.homecare.booking.dto.BookingDtos.CancelBookingRequest("Hết thợ khảo sát"));

        ServiceRequestResponse awaitingAlt = serviceRequestRepository.findById(created3.id()).orElseThrow().getStatus().equals("AWAITING_ALTERNATIVE")
                ? serviceRequestService.getRequest(new ActorContext(customer, AccessMode.PERSONAL, null, Set.of("CUSTOMER"), Set.of(), Set.of(), Set.of()), created3.id())
                : null;
        assertThat(awaitingAlt).isNotNull();
        assertThat(awaitingAlt.fallbackReason()).isEqualTo("DIAGNOSTIC_BOOKING_CANCELLED");

        ServiceRequestResponse fallbackPicked = serviceRequestService.customerSelectFallbackProvider(
                customer,
                created3.id(),
                new SelectFallbackProviderInput(fallbackProviderId, fallbackOfferingId, "QUOTE_REQUIRED", true, 0L, "CREDIT_FULL"));
        assertThat(fallbackPicked.inspectionFee()).isEqualTo(120_000L);
        assertThat(fallbackPicked.inspectionFeePolicy()).isEqualTo("NON_CREDITABLE");
    }

    @Test
    void concurrentDiagnosticAndServiceRequestCancellationMaintainsOrderWithoutDeadlock() throws Exception {
        String customer = "cust-race-" + UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID offeringId = UUID.randomUUID();
        when(providerGrpcClient.verifyOffering(offeringId)).thenReturn(
                com.homecare.provider.v1.VerifyOfferingResponse.newBuilder()
                        .setActive(true)
                        .setProviderId(providerId.toString())
                        .setPriceType("QUOTE_REQUIRED")
                        .setInspectionFee(100_000L)
                        .setInspectionFeePolicy("CREDIT_FULL")
                        .build());

        ServiceRequestResponse created = createRequestWithSavedAddress(
                customer,
                "Khách Race",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(offeringId)
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(true).inspectionFee(0L)
                        .preferredProviderId(providerId).address("22 Hai Bà Trưng, TP. HCM")
                        .issueDescription("Kiểm tra đồng thời").build());
        ServiceRequestResponse booked = serviceRequestService.providerAccept(orgActor("p1", providerId), created.id(), 0L);
        BookingEntity diag = bookingRepository.findById(booked.diagnosticBookingId()).orElseThrow();

        java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var f1 = pool.submit(() -> {
                ready.countDown();
                start.await();
                serviceRequestService.cancelServiceRequest(customer, created.id(), "Hủy yêu cầu song song");
                return "SR_OK";
            });
            var f2 = pool.submit(() -> {
                ready.countDown();
                start.await();
                bookingLifecycleService.cancelBooking(
                        new ActorContext("p1", AccessMode.ORGANIZATION, providerId, Set.of(), Set.of(),
                                Set.of("ORG_ADMIN"), Set.of(com.homecare.common.security.RbacConstants.PERM_BOOKING_DISPATCH)),
                        diag.getId(),
                        EtagSupport.format(diag.getVersion()),
                        new com.homecare.booking.dto.BookingDtos.CancelBookingRequest("Hủy lịch song song"));
                return "BK_OK";
            });
            ready.await(5, java.util.concurrent.TimeUnit.SECONDS);
            start.countDown();

            int succeeded = 0;
            for (var fut : List.of(f1, f2)) {
                try {
                    fut.get(10, java.util.concurrent.TimeUnit.SECONDS);
                    succeeded++;
                } catch (java.util.concurrent.ExecutionException ex) {
                    assertThat(ex.getCause()).isInstanceOfAny(
                            DomainException.class,
                            EtagSupport.PreconditionException.class);
                }
            }
            assertThat(succeeded).isGreaterThanOrEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        BookingEntity diagAfter = bookingRepository.findById(diag.getId()).orElseThrow();
        var srAfter = serviceRequestRepository.findById(created.id()).orElseThrow();
        assertThat(diagAfter.getStatus()).isEqualTo("CANCELLED");
        assertThat(srAfter.getStatus()).isIn("CANCELLED", "AWAITING_ALTERNATIVE");
    }

    @Test
    void enforcesFailClosedAuthoritativeOfferingChecksWithoutDuplicateRpc() {
        String customer = "cust-off-" + UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID otherProviderId = UUID.randomUUID();
        UUID noFeeQuoteOffering = UUID.randomUUID();
        UUID fixedOffering = UUID.randomUUID();
        UUID inactiveOffering = UUID.randomUUID();
        UUID mismatchOffering = UUID.randomUUID();
        UUID downOffering = UUID.randomUUID();
        UUID fallbackOffering = UUID.randomUUID();

        when(providerGrpcClient.verifyOffering(noFeeQuoteOffering)).thenReturn(
                com.homecare.provider.v1.VerifyOfferingResponse.newBuilder()
                        .setActive(true).setProviderId(providerId.toString())
                        .setPriceType("QUOTE_REQUIRED").setInspectionFee(0L).setInspectionFeePolicy("NO_FEE").build());
        when(providerGrpcClient.verifyOffering(fixedOffering)).thenReturn(
                com.homecare.provider.v1.VerifyOfferingResponse.newBuilder()
                        .setActive(true).setProviderId(providerId.toString())
                        .setPriceType("FIXED").setBasePrice(350_000L).setInspectionFee(50_000L).setInspectionFeePolicy("CREDIT_FULL").build());
        when(providerGrpcClient.verifyOffering(inactiveOffering)).thenReturn(
                com.homecare.provider.v1.VerifyOfferingResponse.newBuilder()
                        .setActive(false).setProviderId(providerId.toString()).build());
        when(providerGrpcClient.verifyOffering(mismatchOffering)).thenReturn(
                com.homecare.provider.v1.VerifyOfferingResponse.newBuilder()
                        .setActive(true).setProviderId(otherProviderId.toString()).build());
        when(providerGrpcClient.verifyOffering(downOffering)).thenThrow(new RuntimeException("gRPC down"));
        when(providerGrpcClient.verifyOffering(fallbackOffering)).thenReturn(
                com.homecare.provider.v1.VerifyOfferingResponse.newBuilder()
                        .setActive(true).setProviderId(otherProviderId.toString())
                        .setPriceType("QUOTE_REQUIRED").setInspectionFee(90_000L).setInspectionFeePolicy("CREDIT_FULL").build());

        // 1. Zero-fee offering overrides spoofed client inspectionFee
        var noFeeRes = createRequestWithSavedAddress(customer, "Khách",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(noFeeQuoteOffering)
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(true).inspectionFee(500_000L)
                        .preferredProviderId(providerId).address("Địa chỉ").issueDescription("Sửa")
                        .inspectionFeePolicy("CREDIT_FULL").build());
        assertThat(noFeeRes.inspectionFee()).isZero();
        assertThat(noFeeRes.inspectionFeePolicy()).isEqualTo("NO_FEE");

        // 2. FIXED offering clears spoofed inspectionFee
        var fixedRes = createRequestWithSavedAddress(customer, "Khách",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(fixedOffering)
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(false).inspectionFee(250_000L)
                        .preferredProviderId(providerId).address("Địa chỉ").issueDescription("Sửa")
                        .inspectionFeePolicy("CREDIT_FULL").build());
        assertThat(fixedRes.priceType()).isEqualTo("FIXED");
        assertThat(fixedRes.agreedFixedPrice()).isEqualTo(350_000L);
        assertThat(fixedRes.inspectionFee()).isZero();
        assertThat(fixedRes.inspectionFeePolicy()).isEqualTo("NO_FEE");

        // 3. Reject inactive, provider mismatch, and RPC failure (fail-closed)
        assertThatThrownBy(() -> createRequestWithSavedAddress(customer, "Khách",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(inactiveOffering)
                        .priceType("FIXED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(providerId).address("Địa chỉ").issueDescription("Sửa").build()))
                .isInstanceOf(DomainException.class).extracting("errorCode").isEqualTo("CONFLICT");
        assertThatThrownBy(() -> createRequestWithSavedAddress(customer, "Khách",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(mismatchOffering)
                        .priceType("FIXED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(providerId).address("Địa chỉ").issueDescription("Sửa").build()))
                .isInstanceOf(DomainException.class).extracting("errorCode").isEqualTo("VALIDATION_FAILED");
        assertThatThrownBy(() -> createRequestWithSavedAddress(customer, "Khách",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(downOffering)
                        .priceType("FIXED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(providerId).address("Địa chỉ").issueDescription("Sửa").build()))
                .isInstanceOf(DomainException.class).extracting("errorCode").isEqualTo("SERVICE_NOT_AVAILABLE");

        // 4. Fallback selection invokes verifyOffering exactly once
        serviceRequestService.providerReject(orgActor("p1", providerId), noFeeRes.id(), "Hết thợ");
        var fb = serviceRequestService.customerSelectFallbackProvider(customer, noFeeRes.id(),
                new SelectFallbackProviderInput(otherProviderId, fallbackOffering, "FIXED", true, 0L, "NO_FEE"));
        assertThat(fb.inspectionFee()).isEqualTo(90_000L);
        assertThat(fb.inspectionFeePolicy()).isEqualTo("CREDIT_FULL");
        org.mockito.Mockito.verify(providerGrpcClient, org.mockito.Mockito.times(1))
                .verifyOffering(fallbackOffering, "79", "26734");
    }

    @Test
    void rejectsCancelServiceRequestWhenDiagnosticHasArrivedWorkUpdateWithoutTimestamp() {
        String customer = "cust-arrived-" + UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID offeringId = UUID.randomUUID();
        when(providerGrpcClient.verifyOffering(offeringId)).thenReturn(
                com.homecare.provider.v1.VerifyOfferingResponse.newBuilder()
                        .setActive(true)
                        .setProviderId(providerId.toString())
                        .setPriceType("QUOTE_REQUIRED")
                        .setInspectionFee(50_000L)
                        .setInspectionFeePolicy("CREDIT_FULL")
                        .build());

        var created = createRequestWithSavedAddress(
                customer,
                "Khách",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC").serviceOfferingId(offeringId)
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(true).inspectionFee(50_000L)
                        .preferredProviderId(providerId).address("789 Hai Bà Trưng, TP. Hồ Chí Minh")
                        .issueDescription("Cần khảo sát trước")
                        .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                        .preferredEnd(Instant.now().plus(4, ChronoUnit.HOURS))
                        .inspectionFeePolicy("CREDIT_FULL").build());
        var accepted = serviceRequestService.providerAccept(orgActor("org-1", providerId), created.id(), 0L);
        assertThat(accepted.status()).isEqualTo("DIAGNOSTIC_BOOKED");
        assertThat(accepted.diagnosticBookingId()).isNotNull();

        BookingEntity diag = bookingRepository.findById(accepted.diagnosticBookingId()).orElseThrow();
        diag.setStatus("ASSIGNED");
        diag.setArrivedAt(null);
        bookingRepository.saveAndFlush(diag);

        workUpdateRepository.saveAndFlush(WorkUpdateEntity.builder()
                .id(UUID.randomUUID())
                .bookingId(diag.getId())
                .technicianProfileId("tech-1")
                .kind("ARRIVED")
                .note("Đã đến nơi")
                .createdAt(Instant.now())
                .build());

        assertThatThrownBy(() -> serviceRequestService.cancelServiceRequest(customer, created.id(), "Hủy"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");

        assertThat(bookingRepository.findById(diag.getId()).orElseThrow().getStatus()).isEqualTo("ASSIGNED");
        assertThat(serviceRequestRepository.findById(created.id()).orElseThrow().getStatus())
                .isEqualTo("DIAGNOSTIC_BOOKED");
    }

    @Test
    void enforcesActiveCategoryOnIntakeAndFallbackWhilePreservingInFlightQuotationAcceptanceAndWarranty() {
        UUID providerId = UUID.randomUUID();
        UUID offeringId = UUID.randomUUID();

        when(providerGrpcClient.getServiceCategory("INACTIVE_CAT")).thenReturn(
                com.homecare.provider.v1.GetServiceCategoryResponse.newBuilder()
                        .setFound(true)
                        .setCode("INACTIVE_CAT")
                        .setName("Danh mục tạm ngưng")
                        .setActive(false)
                        .setMinWorkmanshipDays(7)
                        .setMaxWorkmanshipDays(30)
                        .setDefaultWorkmanshipDays(14)
                        .build());

        assertThatThrownBy(() -> createRequestWithSavedAddress(
                "cat-cust-1",
                "Customer",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("INACTIVE_CAT")
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(providerId).address("123 Đường A").issueDescription("Hỏng").build()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");

        UUID warrantyId = UUID.randomUUID();
        when(householdClient.checkWarrantyStatus(warrantyId, "cat-cust-w"))
                .thenReturn(new WarrantyCheckStatus(
                        true, false, warrantyId, UUID.randomUUID(), "INACTIVE_CAT", providerId, "Org", "ACTIVE"));
        ServiceRequestResponse warrantyReq = createRequestWithSavedAddress(
                "cat-cust-w",
                "Customer",
                CreateServiceRequestInput.builder()
                        .requestType("WARRANTY_CLAIM").serviceCategory("INACTIVE_CAT")
                        .priceType("FIXED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .warrantyId(warrantyId).preferredProviderId(providerId)
                        .address("123 Đường A").issueDescription("Bảo hành").build());
        assertThat(warrantyReq.status()).isEqualTo("AWAITING_PROVIDER");

        when(providerGrpcClient.getServiceCategory("CUSTOM_MAINT")).thenReturn(
                com.homecare.provider.v1.GetServiceCategoryResponse.newBuilder()
                        .setFound(true)
                        .setCode("CUSTOM_MAINT")
                        .setName("Bảo dưỡng đặc biệt")
                        .setActive(true)
                        .setMinWorkmanshipDays(0)
                        .setMaxWorkmanshipDays(14)
                        .setDefaultWorkmanshipDays(0)
                        .build());
        when(providerGrpcClient.verifyOffering(offeringId)).thenReturn(
                com.homecare.provider.v1.VerifyOfferingResponse.newBuilder()
                        .setActive(true)
                        .setProviderId(providerId.toString())
                        .setCategory("CUSTOM_MAINT")
                        .setPriceType("QUOTE_REQUIRED")
                        .setInspectionFee(0L)
                        .setInspectionFeePolicy("NO_FEE")
                        .setHasCategoryBounds(true)
                        .setMinWorkmanshipDays(0)
                        .setMaxWorkmanshipDays(14)
                        .setDefaultWorkmanshipDays(0)
                        .build());

        ServiceRequestResponse sr = createRequestWithSavedAddress(
                "cat-cust-2",
                "Customer 2",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("CUSTOM_MAINT").serviceOfferingId(offeringId)
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(providerId).address("123 Đường B").issueDescription("Bảo dưỡng")
                        .preferredStart(Instant.now().plus(3, ChronoUnit.HOURS))
                        .preferredEnd(Instant.now().plus(4, ChronoUnit.HOURS)).build());
        serviceRequestService.providerAccept(orgActor("org-op", providerId), sr.id(), 0L);

        // 0-day workmanship succeeds using category [0, 14] bounds even though code lacks CLEAN/MAINT heuristic
        QuotationResponse quote = quotationService.issueQuotation(
                orgActor("org-op", providerId),
                sr.id(),
                new CreateQuotationInput(
                        List.of(new QuotationItemInput("LABOR", "Bảo dưỡng", 1, 200_000L)),
                        null,
                        null,
                        null,
                        0,
                        "Bảo dưỡng xong"));
        assertThat(quote.status()).isEqualTo("SENT");

        // Category is deactivated mid-flight: fallback offering selection is blocked, but accepting the SENT quote succeeds
        when(providerGrpcClient.getServiceCategory("CUSTOM_MAINT")).thenReturn(
                com.homecare.provider.v1.GetServiceCategoryResponse.newBuilder()
                        .setFound(true)
                        .setCode("CUSTOM_MAINT")
                        .setName("Bảo dưỡng đặc biệt")
                        .setActive(false)
                        .setMinWorkmanshipDays(0)
                        .setMaxWorkmanshipDays(14)
                        .setDefaultWorkmanshipDays(0)
                        .build());

        QuotationResponse acceptedQuote = quotationService.acceptQuotation(
                "cat-cust-2",
                sr.id(),
                quote.id(),
                new AcceptQuotationInput(
                        quote.version(),
                        Instant.now().plus(5, ChronoUnit.HOURS),
                        Instant.now().plus(6, ChronoUnit.HOURS)));
        assertThat(acceptedQuote.status()).isEqualTo("ACCEPTED");
        assertThat(acceptedQuote.repairBookingId()).isNotNull();

        // Fallback selection for an open request rejects inactive category offering
        UUID fallbackProvider = UUID.randomUUID();
        UUID fallbackOffering = UUID.randomUUID();
        ServiceRequestResponse openReq = createRequestWithSavedAddress(
                "cat-cust-3",
                "Customer 3",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("PLUMBING")
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(providerId).address("123 Đường C").issueDescription("Rò nước")
                        .preferredStart(Instant.now().plus(3, ChronoUnit.HOURS))
                        .preferredEnd(Instant.now().plus(4, ChronoUnit.HOURS)).build());
        serviceRequestService.providerAccept(orgActor("org-op", providerId), openReq.id(), 0L);

        // Active DB category bounds [14, 30]: issueQuotation with 45 days must fail VALIDATION_FAILED (not fall back to [7, 90])
        when(providerGrpcClient.getServiceCategory("PLUMBING")).thenReturn(
                GetServiceCategoryResponse.newBuilder()
                        .setFound(true)
                        .setCode("PLUMBING")
                        .setActive(true)
                        .setMinWorkmanshipDays(14)
                        .setMaxWorkmanshipDays(30)
                        .setDefaultWorkmanshipDays(21)
                        .build());
        assertThatThrownBy(() -> quotationService.issueQuotation(
                orgActor("org-op", providerId),
                openReq.id(),
                new CreateQuotationInput(
                        List.of(new QuotationItemInput("LABOR", "Sửa lần 2", 1, 300_000L)),
                        null,
                        null,
                        null,
                        45,
                        "Báo giá vượt giới hạn danh mục")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");

        QuotationResponse q2 = quotationService.issueQuotation(
                orgActor("org-op", providerId),
                openReq.id(),
                new CreateQuotationInput(
                        List.of(new QuotationItemInput("LABOR", "Sửa", 1, 300_000L)),
                        null,
                        null,
                        null,
                        30,
                        "Báo giá"));
        quotationService.rejectQuotation("cat-cust-3", openReq.id(), q2.id(),
                new QuotationService.RejectQuotationInput("Đắt quá"));
        when(providerGrpcClient.verifyOffering(fallbackOffering)).thenReturn(
                VerifyOfferingResponse.newBuilder()
                        .setActive(false)
                        .setCategoryInactive(true)
                        .setWarrantyEligible(true)
                        .setProviderId(fallbackProvider.toString())
                        .build());
        assertThatThrownBy(() -> serviceRequestService.customerSelectFallbackProvider(
                "cat-cust-3",
                openReq.id(),
                SelectFallbackProviderInput.builder()
                        .providerId(fallbackProvider).serviceOfferingId(fallbackOffering)
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(false).inspectionFee(0L).build()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");

        // adjustScope selecting a provider on an inactive category must also fail CONFLICT
        when(providerGrpcClient.getServiceCategory("PLUMBING")).thenReturn(
                com.homecare.provider.v1.GetServiceCategoryResponse.newBuilder()
                        .setFound(true)
                        .setCode("PLUMBING")
                        .setActive(false)
                        .build());
        assertThatThrownBy(() -> serviceRequestService.adjustScope(
                "cat-cust-3",
                openReq.id(),
                new ServiceRequestService.AdjustScopeInput(
                        "Mô tả mới",
                        null,
                        null,
                        fallbackProvider)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");
    }

    @Test
    void rejectsOfferingCategoryMismatchOnIntakeAndFallbackSelection() {
        String customer = "cat-mismatch-cust-" + UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID fallbackProviderId = UUID.randomUUID();
        UUID acOffering = UUID.randomUUID();

        when(providerGrpcClient.getServiceCategory("PLUMBING")).thenReturn(
                GetServiceCategoryResponse.newBuilder()
                        .setFound(true)
                        .setCode("PLUMBING")
                        .setActive(true)
                        .setMinWorkmanshipDays(7)
                        .setMaxWorkmanshipDays(90)
                        .setDefaultWorkmanshipDays(30)
                        .build());
        when(providerGrpcClient.verifyOffering(acOffering)).thenReturn(
                VerifyOfferingResponse.newBuilder()
                        .setActive(true)
                        .setProviderId(providerId.toString())
                        .setCategory("AC_REPAIR_INSTALL")
                        .setPriceType("QUOTE_REQUIRED")
                        .setInspectionFee(50_000L)
                        .setInspectionFeePolicy("CREDIT_FULL")
                        .build());

        assertThatThrownBy(() -> createRequestWithSavedAddress(
                customer,
                "Customer Mismatch",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("PLUMBING").serviceOfferingId(acOffering)
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(providerId).address("123 Đường A").issueDescription("Rò nước")
                        .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                        .preferredEnd(Instant.now().plus(3, ChronoUnit.HOURS)).build()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");

        ServiceRequestResponse openReq = createRequestWithSavedAddress(
                customer,
                "Customer Mismatch",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("PLUMBING")
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .preferredProviderId(providerId).address("123 Đường A").issueDescription("Rò nước")
                        .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                        .preferredEnd(Instant.now().plus(3, ChronoUnit.HOURS)).build());
        serviceRequestService.providerReject(orgActor("org-p1", providerId), openReq.id(), "Bận");

        when(providerGrpcClient.verifyOffering(acOffering)).thenReturn(
                VerifyOfferingResponse.newBuilder()
                        .setActive(true)
                        .setProviderId(fallbackProviderId.toString())
                        .setCategory("AC_REPAIR_INSTALL")
                        .setPriceType("QUOTE_REQUIRED")
                        .setInspectionFee(50_000L)
                        .setInspectionFeePolicy("CREDIT_FULL")
                        .build());

        assertThatThrownBy(() -> serviceRequestService.customerSelectFallbackProvider(
                customer,
                openReq.id(),
                SelectFallbackProviderInput.builder()
                        .providerId(fallbackProviderId).serviceOfferingId(acOffering)
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(false).inspectionFee(0L).build()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void revisedQuotationResolvesAuthoritativeCategoryInsteadOfDeviceType() {
        String customer = "cat-revise-cust-" + UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();

        when(householdClient.verifyDeviceOrFallback(deviceId, customer, "AC_CLEANING_MAINTENANCE"))
                .thenReturn("AC");
        when(providerGrpcClient.getServiceCategory("AC_CLEANING_MAINTENANCE")).thenReturn(
                GetServiceCategoryResponse.newBuilder()
                        .setFound(true)
                        .setCode("AC_CLEANING_MAINTENANCE")
                        .setActive(true)
                        .setMinWorkmanshipDays(0)
                        .setMaxWorkmanshipDays(30)
                        .setDefaultWorkmanshipDays(14)
                        .build());
        when(providerGrpcClient.getServiceCategory("AC")).thenReturn(
                GetServiceCategoryResponse.newBuilder()
                        .setFound(false)
                        .build());

        ServiceRequestResponse req = createRequestWithSavedAddress(
                customer,
                "Customer Revise",
                CreateServiceRequestInput.builder()
                        .requestType("PAID_REPAIR").serviceCategory("AC_CLEANING_MAINTENANCE")
                        .priceType("QUOTE_REQUIRED").requiresOnsiteSurvey(false).inspectionFee(0L)
                        .orderLineId(deviceId).preferredProviderId(providerId)
                        .address("123 Đường B").issueDescription("Vệ sinh máy lạnh")
                        .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                        .preferredEnd(Instant.now().plus(3, ChronoUnit.HOURS)).build());
        serviceRequestService.providerAccept(orgActor("org-p1", providerId), req.id(), 0L);

        QuotationResponse initialQuote = quotationService.issueQuotation(
                orgActor("org-p1", providerId),
                req.id(),
                new CreateQuotationInput(
                        List.of(new QuotationItemInput("LABOR", "Vệ sinh", 1, 200_000L)),
                        null, null, null, 14, "Báo giá ban đầu"));

        Instant repairStart = Instant.now().plus(1, ChronoUnit.DAYS);
        Instant repairEnd = repairStart.plus(1, ChronoUnit.HOURS);
        QuotationResponse acceptedInitial = quotationService.acceptQuotation(
                customer, req.id(), initialQuote.id(), new AcceptQuotationInput(1, repairStart, repairEnd));

        BookingEntity repairBooking = bookingRepository.findById(acceptedInitial.repairBookingId()).orElseThrow();
        repairBooking.setDeviceType("AC");
        repairBooking.setStatus("IN_PROGRESS");
        bookingRepository.saveAndFlush(repairBooking);

        ActorContext providerActor = orgActor("org-p1", providerId);
        // 45 days is valid under fallback [7, 90] for "AC", but MUST fail under authoritative AC_CLEANING_MAINTENANCE [0, 30]
        assertThatThrownBy(() -> quotationService.issueRevisedQuotation(
                providerActor,
                repairBooking.getId(),
                new QuotationService.CreateRevisedQuotationInput(
                        List.of(new QuotationItemInput("MATERIAL", "Nạp gas bổ sung", 1, 150_000L)),
                        "Bổ sung nạp gas",
                        null,
                        45)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");

        QuotationResponse validRevised = quotationService.issueRevisedQuotation(
                providerActor,
                repairBooking.getId(),
                new QuotationService.CreateRevisedQuotationInput(
                        List.of(new QuotationItemInput("MATERIAL", "Nạp gas bổ sung", 1, 150_000L)),
                        "Bổ sung nạp gas",
                        null,
                        14));
        QuotationResponse acceptedRevised = quotationService.acceptRevisedQuotation(
                customer, repairBooking.getId(), validRevised.id(), new AcceptQuotationInput(1));
        assertThat(acceptedRevised.status()).isEqualTo("ACCEPTED");

        // Verify gRPC unavailability fails closed rather than bypassing category bounds or dropping to deviceType fallback
        when(providerGrpcClient.getServiceCategory("AC_CLEANING_MAINTENANCE"))
                .thenThrow(new RuntimeException("provider-service unreachable"));
        assertThatThrownBy(() -> quotationService.issueRevisedQuotation(
                providerActor,
                repairBooking.getId(),
                new QuotationService.CreateRevisedQuotationInput(
                        List.of(new QuotationItemInput("MATERIAL", "Kiểm tra lại", 1, 50_000L)),
                        "Kiểm tra bổ sung",
                        null,
                        14)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("SERVICE_NOT_AVAILABLE");

        // Offering-backed fixed booking without serviceRequestId must also fail closed when verifyOffering fails
        BookingEntity fixedBooking = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID())
                .requesterProfileId(customer)
                .serviceId(UUID.randomUUID())
                .serviceName("Vệ sinh điều hòa")
                .providerId(providerId)
                .bookingType("STANDARD")
                .purpose("REPAIR")
                .deviceType("AC")
                .address("123 Đường B")
                .preferredStart(repairStart)
                .preferredEnd(repairEnd)
                .status("IN_PROGRESS")
                .allocationStatus("ALLOCATED")
                .quotedPrice(200_000L)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build());
        when(providerGrpcClient.verifyOffering(fixedBooking.getServiceId()))
                .thenThrow(new RuntimeException("provider-service unreachable"));
        assertThatThrownBy(() -> quotationService.issueRevisedQuotation(
                providerActor,
                fixedBooking.getId(),
                new QuotationService.CreateRevisedQuotationInput(
                        List.of(new QuotationItemInput("MATERIAL", "Vật tư", 1, 80_000L)),
                        "Bổ sung vật tư",
                        null,
                        45)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("SERVICE_NOT_AVAILABLE");
    }

    private static ActorContext orgActor(String userId, UUID orgId) {
        return new ActorContext(userId, AccessMode.ORGANIZATION, orgId,
                Set.of(), Set.of("ORG_ADMIN"), Set.of(), Set.of());
    }
}
