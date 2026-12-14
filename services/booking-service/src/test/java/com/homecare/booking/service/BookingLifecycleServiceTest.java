package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.springframework.transaction.PlatformTransactionManager;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.homecare.booking.client.CommerceGrpcClientAdapter;
import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.HouseholdVerificationClient.WarrantyVerificationResult;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.dto.PartsDtos.RecordPartsUsageRequest;
import com.homecare.commerce.v1.ClaimInstallationEntitlementResponse;
import com.homecare.commerce.v1.ClaimPartsOrderLineResponse;
import com.homecare.commerce.v1.ReleaseInstallationEntitlementResponse;
import com.homecare.booking.dto.BookingDtos.BookingResponse;
import com.homecare.booking.dto.BookingDtos.CancelBookingRequest;
import com.homecare.booking.dto.BookingDtos.CreateBookingRequest;
import com.homecare.booking.dto.BookingDtos.CreateWorkUpdateRequest;
import com.homecare.booking.dto.BookingDtos.OfferDecisionRequest;
import com.homecare.booking.entity.AssignmentStatus;
import com.homecare.booking.entity.BookingAllocationSagaEntity;
import com.homecare.booking.repository.AssignmentAttemptRepository;
import com.homecare.booking.repository.BookingAllocationSagaRepository;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.booking.repository.BookingPartsUsageRepository;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.booking.repository.WorkUpdateRepository;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.EtagSupport;
import java.util.List;
import java.util.Set;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.provider.v1.ReleaseBookingResponse;
import com.homecare.provider.v1.VerifyOfferingResponse;
import io.grpc.Status;
import com.homecare.booking.dto.BookingExecutionDtos;
import com.homecare.booking.entity.AssignmentAttemptEntity;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.BookingOutboxEventEntity;
import com.homecare.commerce.v1.ReleasePartsOrderLineResponse;
import com.homecare.provider.v1.BookingTechnicianAvailabilityResponse;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@ActiveProfiles("test")
class BookingLifecycleServiceTest {
    @Autowired PlatformTransactionManager transactionManager;

    @BeforeEach
    void configureMarketplaceFixtures() {
        MarketplaceBookingTestFixtures.stubSavedAddressAndCoverage(
                householdVerificationClient, providerGrpcClient);
    }

    @Autowired
    private BookingLifecycleService service;

    @Autowired
    private BookingExecutionService executionService;

    @Autowired
    private BookingAcceptanceService acceptanceService;

    @Autowired
    private BookingPartsService bookingPartsService;

    @Autowired
    private BookingAllocationSagaRepository sagaRepository;

    @Autowired
    private AssignmentAttemptRepository attemptRepository;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private AssignmentCompensationRecoveryWorker recoveryWorker;

    @Autowired
    private BookingOutboxEventRepository outboxEventRepository;

    @MockitoBean
    private ProviderGrpcClientAdapter providerGrpcClient;

    @MockitoBean
    private HouseholdVerificationClient householdVerificationClient;

    @MockitoBean
    private CommerceGrpcClientAdapter commerceGrpcClient;

    @Test
    void executesImmediateAutoDispatchSagaPersistsOutboxAndEnforcesStateMachine() {
        UUID serviceId = UUID.fromString("33333333-3333-3333-3333-333333333301");
        UUID providerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID techId = UUID.fromString("44444444-4444-4444-4444-444444444401");

        when(householdVerificationClient.verifyDeviceOrFallback(any(), anyString(), any()))
                .thenReturn("AC");
        when(providerGrpcClient.verifyOffering(serviceId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setProviderId(providerId.toString())
                        .setName("Vệ sinh Máy lạnh")
                        .setBasePrice(250_000L)
                        .setActive(true)
                        .setCategory("AC")
                        .setEstimatedDurationMinutes(60)
                        .build());
        when(providerGrpcClient.allocateTechnician(any(), anyString(), any(), any(), anyString(), any(), any(), any(), anyBoolean(), ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(techId.toString())
                        .setTechnicianProfileId("demo-technician")
                        .setTechnicianName("Trần Văn Kỹ Thuật")
                        .setProviderId(providerId.toString())
                        .build());

        BookingResponse created = service.createBooking(
                "customer-sub-1",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceId(UUID.randomUUID())
                        .deviceType("AC")
                        .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                        .address("123 Lê Lợi, Q1")
                        .notes("Máy lạnh chảy nước")
                        .build()));

        assertThat(created.status()).isEqualTo("ASSIGNED");
        assertThat(created.allocationStatus()).isEqualTo("ALLOCATED");
        assertThat(created.assignedTechnicianId()).isEqualTo(techId);
        assertThat(created.bookingType()).isEqualTo("STANDARD");
        assertThat(created.quotedPrice()).isEqualTo(250_000L);

        BookingAllocationSagaEntity saga = sagaRepository.findByBookingId(created.id()).orElseThrow();
        assertThat(saga.getSagaStatus()).isEqualTo("ALLOCATED");
        assertThat(saga.getCurrentStep()).isEqualTo("COMPLETED");
        assertThat(outboxEventRepository.findAll()).isNotEmpty();

        ActorContext customerActor = new ActorContext(
                "customer-sub-1", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_CUSTOMER), Set.of(), Set.of(), Set.of());
        ActorContext otherCustomerActor = new ActorContext(
                "other-customer-sub", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_CUSTOMER), Set.of(), Set.of(), Set.of());
        ActorContext techActor = new ActorContext(
                "demo-technician", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_TECHNICIAN), Set.of(), Set.of(), Set.of());

        assertThatThrownBy(() -> service.appendWorkUpdate(
                otherCustomerActor,
                created.id(),
                EtagSupport.format(created.version()),
                new CreateWorkUpdateRequest("COMPLETED", "Attempted hijack")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");

        assertThat(service.listBookingsPage(
                new ActorContext("org-operator-sub", AccessMode.PERSONAL, null,
                        Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(), Set.of(), Set.of()),
                1, 20, null, null).items())
                .isEmpty();
        assertThat(service.listBookingsPage(customerActor, 1, 20, null, null).items())
                .extracting(BookingResponse::id)
                .contains(created.id());

        var activeRepair = service.listBookingsPage(customerActor, 1, 1, null, null, "REPAIR", false);
        assertThat(activeRepair.items()).extracting(BookingResponse::id).containsExactly(created.id());
        assertThat(activeRepair.pagination().totalItems()).isEqualTo(1L);
        assertThat(service.listBookingsPage(customerActor, 1, 1, null, null, "DIAGNOSTIC", false).items()).isEmpty();
        assertThat(service.listBookingsPage(customerActor, 1, 1, null, null, "REPAIR", true).items()).isEmpty();
        assertThat(service.listBookingsPage(otherCustomerActor, 1, 1, null, null, "REPAIR", false).items()).isEmpty();

        when(providerGrpcClient.commitBookingAllocation(created.id(), techId, created.assignmentGeneration()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setAssignmentStatus(AssignmentStatus.COMMITTED.name())
                        .setAssignmentGeneration(created.assignmentGeneration())
                        .build());
        BookingResponse committed = service.acceptBookingOffer(
                techActor, created.id(), new OfferDecisionRequest(created.assignmentGeneration(), null),
                EtagSupport.format(created.version()));
        BookingResponse inProgress = service.appendWorkUpdate(
                techActor,
                created.id(),
                EtagSupport.format(committed.version()),
                new CreateWorkUpdateRequest("STARTED", "Đã tới nhà khách hàng"));
        assertThat(inProgress.status()).isEqualTo("IN_PROGRESS");

        assertThatThrownBy(() -> service.cancelBooking(
                customerActor,
                created.id(),
                EtagSupport.format(inProgress.version()),
                new CancelBookingRequest("Đổi ý")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("BOOKING_INVALID_STATE");

        var ev = executionService.uploadWorkEvidence(
                techActor, created.id(), "done.jpg", "image/jpeg", new byte[]{1, 2, 3});
        BookingResponse pending = executionService.submitCompletionForAcceptance(
                techActor,
                created.id(),
                EtagSupport.format(inProgress.version()),
                new BookingExecutionDtos.SubmitCompletionRequest(
                        "Đã vệ sinh và nạp gas đầy đủ", List.of(ev.id())));
        assertThat(pending.status()).isEqualTo("COMPLETED_PENDING_ACCEPTANCE");
        BookingResponse accepted = acceptanceService.acceptBooking(
                customerActor,
                created.id(),
                EtagSupport.format(pending.version()),
                new BookingExecutionDtos.AcceptBookingRequest("Hài lòng"));
        assertThat(accepted.status()).isEqualTo("ACCEPTED");
        assertThat(service.verifyReviewEligibility(created.id(), "customer-sub-1").eligible()).isTrue();
    }

    @Test
    void enforcesWarrantyClaimZeroPriceAndStrictOrganizationLockOrRejectsExpiredWarranty() {
        UUID serviceId = UUID.fromString("33333333-3333-3333-3333-333333333302");
        UUID orgId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID techId = UUID.fromString("44444444-4444-4444-4444-444444444401");
        UUID activeWarrantyId = UUID.randomUUID();
        UUID expiredWarrantyId = UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();

        when(householdVerificationClient.verifyWarranty(eq(activeWarrantyId), eq("customer-sub-w")))
                .thenReturn(new WarrantyVerificationResult(
                        activeWarrantyId, deviceId, "AC", orgId, "Điện Lạnh Bách Khoa Sài Gòn"));
        when(householdVerificationClient.verifyWarranty(eq(expiredWarrantyId), eq("customer-sub-w")))
                .thenThrow(new DomainException(
                        HttpStatus.CONFLICT,
                        "WARRANTY_EXPIRED",
                        "Warranty has expired; please book a paid repair service instead."));

        when(providerGrpcClient.verifyOffering(serviceId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setProviderId(orgId.toString())
                        .setName("Sửa chữa Máy lạnh Inverter")
                        .setBasePrice(450_000L)
                        .setActive(true)
                        .setCategory("AC")
                        .setEstimatedDurationMinutes(90)
                        .build());
        when(providerGrpcClient.allocateTechnician(
                any(), anyString(), any(), eq(serviceId), eq("AC"), any(), any(), eq(orgId), eq(true), ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(techId.toString())
                        .setTechnicianProfileId("demo-technician")
                        .setTechnicianName("Trần Văn Kỹ Thuật")
                        .setProviderId(orgId.toString())
                        .build());

        BookingResponse warrantyBooking = service.createBooking(
                "customer-sub-w",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceId(deviceId)
                        .deviceType("AC")
                        .preferredStart(Instant.now().plus(3, ChronoUnit.HOURS))
                        .address("12 Nguyễn Huệ, Q1")
                        .notes("Bảo hành bo mạch máy lạnh")
                        .bookingType("WARRANTY_CLAIM")
                        .warrantyId(activeWarrantyId)
                        .preferredProviderId(orgId)
                        .build()));

        assertThat(warrantyBooking.bookingType()).isEqualTo("WARRANTY_CLAIM");
        assertThat(warrantyBooking.warrantyId()).isEqualTo(activeWarrantyId);
        assertThat(warrantyBooking.quotedPrice()).isZero();
        assertThat(warrantyBooking.providerId()).isEqualTo(orgId);
        assertThat(warrantyBooking.status()).isEqualTo("ASSIGNED");

        assertThatThrownBy(() -> service.createBooking(
                "customer-sub-w",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceId(deviceId)
                        .deviceType("AC")
                        .preferredStart(Instant.now().plus(3, ChronoUnit.HOURS))
                        .address("12 Nguyễn Huệ, Q1")
                        .notes("Bảo hành thẻ đã hết hạn")
                        .bookingType("WARRANTY_CLAIM")
                        .warrantyId(expiredWarrantyId)
                        .preferredProviderId(orgId)
                        .build())))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("WARRANTY_EXPIRED");
    }

    @Test
    void rejectsStandardBookingWhenInfeasibleAndDegradesWarrantyClaimToRequested() {
        UUID serviceId = UUID.fromString("33333333-3333-3333-3333-333333333302");
        when(householdVerificationClient.verifyDeviceOrFallback(any(), anyString(), any()))
                .thenReturn("AC");
        when(providerGrpcClient.verifyOffering(serviceId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setProviderId("11111111-1111-1111-1111-111111111111")
                        .setName("Sửa Máy lạnh")
                        .setBasePrice(450_000L)
                        .setActive(true)
                        .setCategory("AC")
                        .setEstimatedDurationMinutes(90)
                        .build());
        when(providerGrpcClient.allocateTechnician(any(), anyString(), any(), any(), anyString(), any(), any(), any(), anyBoolean(), ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(false)
                        .setOutcomeStatus("INFEASIBLE")
                        .setFailureReason("NO_AVAILABLE_TECHNICIAN")
                        .build());

        long beforeCount = bookingRepository.count();
        assertThatThrownBy(() -> service.createBooking(
                "customer-sub-2",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceType("AC")
                        .preferredStart(Instant.now().plus(4, ChronoUnit.HOURS))
                        .address("45 Nguyễn Huệ, Q1")
                        .build())))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("NO_AVAILABLE_TECHNICIAN");
        assertThat(bookingRepository.count()).isEqualTo(beforeCount);

        UUID warrantyId = UUID.randomUUID();
        UUID providerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        when(householdVerificationClient.verifyWarranty(warrantyId, "customer-sub-2"))
                .thenReturn(new HouseholdVerificationClient.WarrantyVerificationResult(
                        warrantyId, UUID.randomUUID(), "AC", providerId, "HomeCare Partner"));
        BookingResponse created = service.createBooking(
                "customer-sub-2",
                CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .bookingType("WARRANTY_CLAIM")
                        .warrantyId(warrantyId)
                        .deviceType("AC")
                        .preferredStart(Instant.now().plus(5, ChronoUnit.HOURS))
                        .address("45 Nguyễn Huệ, Q1")
                        .build());

        assertThat(created.status()).isEqualTo("REQUESTED");
        assertThat(created.allocationStatus()).isEqualTo("UNALLOCATED");

        BookingAllocationSagaEntity saga = sagaRepository.findByBookingId(created.id()).orElseThrow();
        assertThat(saga.getSagaStatus()).isEqualTo("FAILED");
        assertThat(saga.getFailureReason()).isEqualTo("NO_AVAILABLE_TECHNICIAN");
    }

    @Test
    void enforcesFailClosedOfferingInvalidScheduleStateJumpsIfMatchAndOrgMembership() {
        UUID serviceId = UUID.fromString("33333333-3333-3333-3333-333333333301");
        UUID providerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID techId = UUID.fromString("44444444-4444-4444-4444-444444444401");
        Instant start = Instant.now().plus(2, ChronoUnit.HOURS);

        when(householdVerificationClient.verifyDeviceOrFallback(any(), anyString(), any()))
                .thenReturn("AC");
        when(providerGrpcClient.verifyOffering(serviceId))
                .thenThrow(new RuntimeException("provider gRPC down"))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setProviderId(providerId.toString())
                        .setName("Ve sinh May lanh")
                        .setBasePrice(250_000L)
                        .setActive(true)
                        .setCategory("AC")
                        .setEstimatedDurationMinutes(60)
                        .build());

        // (a) VerifyOffering unreachable must fail closed instead of falling back to 250k price
        assertThatThrownBy(() -> service.createBooking(
                "customer-fail-closed",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceType("AC")
                        .preferredStart(start)
                        .preferredEnd(start.plus(1, ChronoUnit.HOURS))
                        .address("123 Le Loi")
                        .build())))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("SERVICE_NOT_AVAILABLE");

        // Create a valid ASSIGNED booking to verify state machine, If-Match, and org membership checks
        when(providerGrpcClient.allocateTechnician(any(), anyString(), any(), any(), anyString(), any(), any(), any(), anyBoolean(), ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(techId.toString())
                        .setTechnicianProfileId("demo-technician")
                        .setTechnicianName("Tran Van Ky Thuat")
                        .setProviderId(providerId.toString())
                        .build());

        BookingResponse assigned = service.createBooking(
                "customer-sec-1",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceType("AC")
                        .preferredStart(start)
                        .preferredEnd(start.plus(1, ChronoUnit.HOURS))
                        .address("123 Le Loi")
                        .build()));

        ActorContext demoTech = new ActorContext(
                "demo-technician", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_TECHNICIAN), Set.of(), Set.of(), Set.of());

        // (c) Missing If-Match must be rejected; jumping ASSIGNED -> COMPLETED must be rejected
        assertThatThrownBy(() -> service.appendWorkUpdate(
                demoTech,
                assigned.id(),
                null,
                new CreateWorkUpdateRequest("STARTED", "Arrived")))
                .isInstanceOf(EtagSupport.PreconditionException.class)
                .extracting("errorCode")
                .isEqualTo("PRECONDITION_REQUIRED");

        assertThatThrownBy(() -> executionService.submitCompletionForAcceptance(
                demoTech,
                assigned.id(),
                EtagSupport.format(assigned.version()),
                new BookingExecutionDtos.SubmitCompletionRequest("Skipped STARTED", List.of())))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("BOOKING_INVALID_STATE");

        // (d) Technician in same org without org-wide permission must NOT see another tech's booking (#7 -> 404)
        ActorContext otherTechInOrg = new ActorContext(
                "other-tech-in-org", AccessMode.ORGANIZATION, providerId,
                Set.of(RbacConstants.ROLE_TECHNICIAN), Set.of(RbacConstants.PERM_BOOKING_READ),
                Set.of("ORG_TECHNICIAN"), Set.of());
        assertThat(service.listBookingsPage(otherTechInOrg, 1, 20, null, null).items()).isEmpty();
        assertThatThrownBy(() -> service.getBooking(otherTechInOrg, assigned.id()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("BOOKING_NOT_FOUND");

        ActorContext validOrgOperator = new ActorContext(
                "valid-org-operator", AccessMode.ORGANIZATION, providerId,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of("ORG_OWNER"), Set.of(RbacConstants.PERM_BOOKING_READ, RbacConstants.PERM_BOOKING_DISPATCH));
        assertThat(service.getBooking(validOrgOperator, assigned.id()).id())
                .isEqualTo(assigned.id());

        // REQUESTED -> IN_PROGRESS must be rejected (use WARRANTY_CLAIM unallocated to enter REQUESTED state)
        UUID wReqId = UUID.randomUUID();
        when(householdVerificationClient.verifyWarranty(wReqId, "customer-sec-2"))
                .thenReturn(new HouseholdVerificationClient.WarrantyVerificationResult(
                        wReqId, UUID.randomUUID(), "AC", providerId, "HomeCare Partner"));
        when(providerGrpcClient.allocateTechnician(any(), anyString(), any(), any(), anyString(), any(), any(), any(), anyBoolean(), ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(false)
                        .setFailureReason("NO_AVAILABLE_TECHNICIAN")
                        .build());
        BookingResponse requested = service.createBooking(
                "customer-sec-2",
                CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .bookingType("WARRANTY_CLAIM")
                        .warrantyId(wReqId)
                        .deviceType("AC")
                        .preferredStart(start.plus(3, ChronoUnit.HOURS))
                        .address("123 Le Loi")
                        .build());
        assertThatThrownBy(() -> service.appendWorkUpdate(
                validOrgOperator, requested.id(),
                EtagSupport.format(requested.version()),
                new CreateWorkUpdateRequest("STARTED", "Trying without assigned tech")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("BOOKING_INVALID_STATE");
    }

    @Test
    void handlesSagaTimeoutReconciliationCancelledCompensationAndManualIntervention() {
        UUID serviceId = UUID.fromString("33333333-3333-3333-3333-333333333301");
        UUID providerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID techId = UUID.fromString("44444444-4444-4444-4444-444444444401");
        Instant start = Instant.now().plus(6, ChronoUnit.HOURS);

        when(householdVerificationClient.verifyDeviceOrFallback(any(), anyString(), anyString())).thenReturn("AC");
        when(providerGrpcClient.verifyOffering(serviceId)).thenReturn(VerifyOfferingResponse.newBuilder()
                .setServiceId(serviceId.toString()).setProviderId(providerId.toString())
                .setName("Sửa Máy lạnh").setBasePrice(450_000L)
                .setActive(true).setCategory("AC").setEstimatedDurationMinutes(90).build());

        // 1. createBooking gRPC timeout -> RECONCILIATION_PENDING + AssignmentAttemptEntity
        when(providerGrpcClient.allocateTechnician(any(), anyString(), any(), any(), anyString(), any(), any(), any(), anyBoolean(), ArgumentMatchers.any()))
                .thenThrow(Status.DEADLINE_EXCEEDED.asRuntimeException());
        BookingResponse pending = service.createBooking("timeout-cust-1",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceType("AC")
                        .preferredStart(start)
                        .address("Addr")
                        .build()));
        assertThat(pending.allocationStatus()).isEqualTo("RECONCILIATION_PENDING");
        var pendingAttempts = attemptRepository.findByBookingIdOrderByCreatedAtDesc(pending.id());
        assertThat(pendingAttempts).hasSize(1);
        assertThat(pendingAttempts.getFirst().getStatus()).isEqualTo("RECONCILIATION_PENDING");

        // Strict allowlist blocks manual assignTechnician while RECONCILIATION_PENDING
        ActorContext admin = new ActorContext("admin", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_ADMIN), Set.of(RbacConstants.PERM_ADMIN_ALL), Set.of(), Set.of());
        assertThatThrownBy(() -> service.assignTechnician(
                admin, pending.id(), techId, EtagSupport.format(pending.version())))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("BOOKING_INVALID_STATE");

        // Recovery worker reconciles RECONCILIATION_PENDING -> ASSIGNED + ALLOCATED
        var attempt = pendingAttempts.getFirst();
        attempt.setNextAttemptAt(Instant.now().minusSeconds(1));
        attemptRepository.saveAndFlush(attempt);
        doReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true).setTechnicianId(techId.toString())
                        .setTechnicianProfileId("tech-1").setTechnicianName("Tech 1")
                        .setProviderId(providerId.toString()).build())
                .when(providerGrpcClient).allocateTechnician(
                        eq(attempt.getOperationId()), anyString(), eq(pending.id()), any(), anyString(), any(), any(), any(), anyBoolean(), ArgumentMatchers.any());
        recoveryWorker.recoverPendingAttempts();
        var reconciledBooking = bookingRepository.findById(pending.id()).orElseThrow();
        assertThat(reconciledBooking.getStatus()).isEqualTo("ASSIGNED");
        assertThat(reconciledBooking.getAllocationStatus()).isEqualTo("ALLOCATED");

        // 2. assignTechnician timeout -> 503 + RECONCILIATION_PENDING; if booking cancelled before recovery -> COMPENSATED
        UUID wReq2Id = UUID.randomUUID();
        when(householdVerificationClient.verifyWarranty(wReq2Id, "timeout-cust-2"))
                .thenReturn(new HouseholdVerificationClient.WarrantyVerificationResult(
                        wReq2Id, UUID.randomUUID(), "AC", providerId, "HomeCare Partner"));
        doReturn(AllocateTechnicianResponse.newBuilder().setAllocated(false).setFailureReason("BUSY").build())
                .when(providerGrpcClient).allocateTechnician(any(), anyString(), any(), any(), anyString(), any(), any(), any(), anyBoolean(), ArgumentMatchers.any());
        BookingResponse req2 = service.createBooking("timeout-cust-2",
                CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .bookingType("WARRANTY_CLAIM")
                        .warrantyId(wReq2Id)
                        .deviceType("AC")
                        .preferredStart(start.plus(4, ChronoUnit.HOURS))
                        .address("Addr 2")
                        .build());
        assertThat(req2.allocationStatus()).isEqualTo("UNALLOCATED");

        when(providerGrpcClient.assignTechnician(any(), eq(req2.id()), any(), anyString(), any(), any(), any(), eq(techId)))
                .thenThrow(Status.UNAVAILABLE.asRuntimeException());
        assertThatThrownBy(() -> service.assignTechnician(
                admin, req2.id(), techId, EtagSupport.format(req2.version())))
                .isInstanceOf(DomainException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        var attempt2 = attemptRepository.findByBookingIdOrderByCreatedAtDesc(req2.id()).getFirst();
        assertThat(attempt2.getStatus()).isEqualTo("RECONCILIATION_PENDING");
        // Cancel booking before recovery worker completes; recovery sees allocated=true + CANCELLED -> ReleaseBooking -> COMPENSATED
        var b2 = bookingRepository.findById(req2.id()).orElseThrow();
        b2.setStatus("CANCELLED");
        bookingRepository.saveAndFlush(b2);
        attempt2.setNextAttemptAt(Instant.now().minusSeconds(1));
        attempt2.setRetryCount(AssignmentCompensationRecoveryWorker.MAX_RETRIES - 2);
        attemptRepository.saveAndFlush(attempt2);

        doReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true).setTechnicianId(techId.toString())
                        .setTechnicianProfileId("tech-1").setTechnicianName("Tech 1")
                        .setProviderId(providerId.toString()).build())
                .when(providerGrpcClient).assignTechnician(eq(attempt2.getOperationId()), eq(req2.id()), any(), anyString(), any(), any(), any(), eq(techId));
        doReturn(ReleaseBookingResponse.newBuilder().setReleased(true).setStatus("RELEASED").build())
                .when(providerGrpcClient).releaseBooking(eq(req2.id()), eq(attempt2.getOperationId()), anyString());
        recoveryWorker.recoverPendingAttempts();
        assertThat(attemptRepository.findById(attempt2.getOperationId()).orElseThrow().getStatus()).isEqualTo("COMPENSATED");

        // 3. Exhausted MAX_RETRIES -> MANUAL_INTERVENTION (never FAILED)
        var attempt3 = attemptRepository.saveAndFlush(AssignmentAttemptEntity.builder()
                .operationId(UUID.randomUUID())
                .bookingId(req2.id())
                .serviceId(serviceId)
                .deviceType("AC")
                .preferredStart(start)
                .preferredEnd(start.plus(90, ChronoUnit.MINUTES))
                .strictProviderMatch(false)
                .status("COMPENSATION_PENDING")
                .retryCount(AssignmentCompensationRecoveryWorker.MAX_RETRIES - 1)
                .nextAttemptAt(Instant.now().minusSeconds(1))
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build());
        doThrow(Status.UNAVAILABLE.asRuntimeException())
                .when(providerGrpcClient).releaseBooking(eq(req2.id()), eq(attempt3.getOperationId()), anyString());
        recoveryWorker.recoverPendingAttempts();
        assertThat(attemptRepository.findById(attempt3.getOperationId()).orElseThrow().getStatus())
                .isEqualTo("MANUAL_INTERVENTION");
    }

    @Test
    void listsAssignmentCandidatesWhenWaitingForPartsIsUnallocated() {
        UUID serviceId = UUID.fromString("33333333-3333-3333-3333-333333333309");
        UUID providerId = UUID.fromString("11111111-1111-1111-1111-111111111119");
        UUID techId = UUID.fromString("44444444-4444-4444-4444-444444444409");
        UUID bookingId = UUID.randomUUID();

        bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(bookingId)
                .requesterProfileId("customer-wfp")
                .serviceId(serviceId)
                .serviceName("Sửa máy lạnh")
                .providerId(providerId)
                .preferredProviderId(providerId)
                .bookingType("STANDARD")
                .purpose("REPAIR")
                .deviceType("AIR_CONDITIONER")
                .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                .preferredEnd(Instant.now().plus(3, ChronoUnit.HOURS))
                .address("123 Lê Lợi")
                .status("WAITING_FOR_PARTS")
                .allocationStatus("UNALLOCATED")
                .quotedPrice(250_000L)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build());

        when(providerGrpcClient.listBookingTechnicianAvailability(any()))
                .thenReturn(BookingTechnicianAvailabilityResponse.newBuilder()
                        .addCandidates(BookingTechnicianAvailabilityResponse.Candidate.newBuilder()
                                .setTechnicianId(techId.toString())
                                .setFullName("Nguyễn Văn A")
                                .addSpecialties("AIR_CONDITIONER")
                                .setUnavailableReason("")
                                .build())
                        .build());

        ActorContext orgActor = new ActorContext(
                "org-admin", AccessMode.ORGANIZATION, providerId,
                Set.of(), Set.of(), Set.of("ORG_ADMIN"), Set.of("booking:dispatch"));
        var candidates = service.listAssignmentCandidates(orgActor, bookingId);
        assertThat(candidates).hasSize(1);
        assertThat(candidates.getFirst().technicianId()).isEqualTo(techId.toString());
        assertThat(candidates.getFirst().unavailableReason()).isEmpty();
    }

    @Test
    void outboxEventTransitionsToDeadAfterMaxRetries() {
        var rabbit = mock(RabbitTemplate.class);
        doThrow(new RuntimeException("broker down")).when(rabbit).convertAndSend(anyString(), anyString(), anyString(), ArgumentMatchers.any(CorrelationData.class));
        var worker = new BookingOutboxRelayWorker(
                outboxEventRepository,
                rabbit,
                mock(ProviderGrpcClientAdapter.class),
                new ObjectMapper(),
                mock(BookingPartsUsageRepository.class),
                mock(WorkUpdateRepository.class), transactionManager);
        var event = outboxEventRepository.saveAndFlush(BookingOutboxEventEntity.builder()
                .id(UUID.randomUUID())
                .aggregateType("Booking")
                .aggregateId(UUID.randomUUID())
                .eventType("booking.requested.v1")
                .routingKey("booking.requested.v1")
                .payloadJson("{}")
                .status("PENDING")
                .retryCount(BookingOutboxRelayWorker.MAX_RETRIES - 1)
                .nextAttemptAt(Instant.now().minusSeconds(1))
                .createdAt(Instant.now())
                .build());
        worker.relayPendingEvents();
        var updated = outboxEventRepository.findById(event.getId()).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo("DEAD");
        assertThat(updated.getRetryCount()).isEqualTo(BookingOutboxRelayWorker.MAX_RETRIES);
    }

    @Test
    void installationBookingEnforcesCommerceEntitlementAndReleasesPreArrivalCancel() {
        UUID serviceId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID addressId = UUID.randomUUID();
        when(providerGrpcClient.verifyOffering(serviceId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setActive(true)
                        .setProviderId(providerId.toString())
                        .setProviderName("Điện Lạnh Minh Tâm")
                        .setName("Lắp đặt")
                        .setBasePrice(350_000L)
                        .setCategory("AIR_CONDITIONER")
                        .setCategoryName("Máy lạnh")
                        .setEstimatedDurationMinutes(60)
                        .build());

        assertThatThrownBy(() -> service.createBooking(
                "cust-bypass-1",
                new CreateBookingRequest(
                        serviceId, null, "AIR_CONDITIONER",
                        Instant.now().plus(4, ChronoUnit.HOURS), null,
                        "12 Lê Lợi", null, "STANDARD", null, null, addressId,
                        null, null, "INSTALLATION", List.of())))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("orderLineId");

        UUID orderId = UUID.randomUUID();
        UUID orderLineId = UUID.randomUUID();
        when(commerceGrpcClient.claimInstallationEntitlement(
                eq(orderLineId), eq("cust-bypass-1"), any(), eq(providerId), eq(serviceId)))
                .thenReturn(ClaimInstallationEntitlementResponse.newBuilder()
                        .setClaimed(false)
                        .setReason("Product must be delivered before scheduling installation.")
                        .build());
        assertThatThrownBy(() -> service.createBooking(
                "cust-bypass-1",
                new CreateBookingRequest(
                        serviceId, null, "AIR_CONDITIONER",
                        Instant.now().plus(4, ChronoUnit.HOURS), null,
                        "12 Lê Lợi", null, "STANDARD", null, null, addressId,
                        orderId, orderLineId, "INSTALLATION", List.of())))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("delivered");

        when(commerceGrpcClient.claimInstallationEntitlement(
                eq(orderLineId), eq("cust-bypass-1"), any(), eq(providerId), eq(serviceId)))
                .thenReturn(ClaimInstallationEntitlementResponse.newBuilder()
                        .setClaimed(true)
                        .setOrderId(orderId.toString())
                        .setInstallAmount(0L)
                        .setProductReady(true)
                        .build());
        when(providerGrpcClient.allocateTechnician(any(), anyString(), any(), any(), anyString(), any(), any(), any(), anyBoolean(), ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(UUID.randomUUID().toString())
                        .setTechnicianProfileId("tech-inst-1")
                        .setTechnicianName("KTV Lắp")
                        .setProviderId(providerId.toString())
                        .build());
        when(commerceGrpcClient.releaseInstallationEntitlement(eq(orderLineId), any(), anyString()))
                .thenReturn(ReleaseInstallationEntitlementResponse.newBuilder()
                        .setReleased(true)
                        .setEntitlementStatus("ACTIVE")
                        .build());

        BookingResponse created = service.createBooking(
                "cust-bypass-1",
                new CreateBookingRequest(
                        serviceId, null, "AIR_CONDITIONER",
                        Instant.now().plus(4, ChronoUnit.HOURS), null,
                        "12 Lê Lợi", null, "STANDARD", null, null, addressId,
                        orderId, orderLineId, "INSTALLATION", List.of()));
        assertThat(created.quotedPrice()).isZero();
        assertThat(bookingRepository.findById(created.id()).orElseThrow().isProductReady()).isTrue();

        ActorContext custActor = new ActorContext(
                "cust-bypass-1", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_CUSTOMER), Set.of(), Set.of(), Set.of());
        String etag = EtagSupport.format(bookingRepository.findById(created.id()).orElseThrow().getVersion());
        service.cancelBooking(custActor, created.id(), etag, new CancelBookingRequest("Đổi giờ lắp"));
        verify(commerceGrpcClient).releaseInstallationEntitlement(
                eq(orderLineId), eq(created.id()), anyString());
        assertThat(outboxEventRepository.findAll().stream()
                .noneMatch(e -> created.id().equals(e.getAggregateId()) && "INSTALLATION_CANCELLED".equals(e.getEventType())))
                .isTrue();
    }

    @Test
    void partsUsageOrderLineValidationRejectsUnverifiedAndOverConsumedParts() {
        UUID bookingId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();
        UUID orderLineId = UUID.randomUUID();
        bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(bookingId)
                .requesterProfileId("cust-parts-1")
                .serviceId(UUID.randomUUID())
                .serviceName("Sửa điều hòa")
                .providerId(providerId)
                .deviceId(deviceId)
                .deviceType("AC")
                .preferredStart(Instant.now().plus(1, ChronoUnit.HOURS))
                .preferredEnd(Instant.now().plus(2, ChronoUnit.HOURS))
                .address("123 Lê Lợi")
                .status("IN_PROGRESS")
                .allocationStatus("ALLOCATED")
                .assignedTechnicianProfileId("tech-parts-1")
                .quotedPrice(250_000L)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build());

        when(commerceGrpcClient.claimPartsOrderLine(argThat(cmd ->
                cmd != null
                        && orderLineId.equals(cmd.orderLineId())
                        && "cust-parts-1".equals(cmd.customerProfileId())
                        && deviceId.equals(cmd.targetDeviceId())
                        && cmd.quantity() == 2
                        && bookingId.equals(cmd.bookingId()))))
                .thenReturn(ClaimPartsOrderLineResponse.newBuilder()
                        .setClaimed(false)
                        .setReason("Order line has not been delivered or exceeds remaining consumable quantity.")
                        .build());

        ActorContext techActor = new ActorContext(
                "tech-parts-1", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_TECHNICIAN), Set.of(), Set.of(), Set.of());

        assertThatThrownBy(() -> bookingPartsService.recordPartsUsage(
                techActor,
                bookingId,
                new RecordPartsUsageRequest(
                        null, orderLineId, "Bo mạch", "PCB-01", 2, "PROVIDER_SUPPLIER",
                        300_000L, "NONE", null, null, null, null, null)))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("remaining");

        when(commerceGrpcClient.claimPartsOrderLine(argThat(cmd ->
                cmd != null
                        && orderLineId.equals(cmd.orderLineId())
                        && "cust-parts-1".equals(cmd.customerProfileId())
                        && deviceId.equals(cmd.targetDeviceId())
                        && cmd.quantity() == 1
                        && bookingId.equals(cmd.bookingId()))))
                .thenReturn(ClaimPartsOrderLineResponse.newBuilder()
                        .setClaimed(true)
                        .setProductName("Bo mạch")
                        .setRemainingQuantity(0)
                        .build());

        var recorded = bookingPartsService.recordPartsUsage(
                techActor,
                bookingId,
                new RecordPartsUsageRequest(
                        null, orderLineId, "Bo mạch", "PCB-01", 1, "PROVIDER_SUPPLIER",
                        300_000L, "NONE", null, null, null, null, null));
        assertThat(recorded.orderLineId()).isEqualTo(orderLineId);

        // CUSTOMER_SUPPLIED without orderLineId still works without Commerce lookup (orderLineId == null preserved)
        var legacyPart = bookingPartsService.recordPartsUsage(
                techActor,
                bookingId,
                RecordPartsUsageRequest.builder()
                        .partName("Van gas")
                        .partCode("VALVE-1")
                        .quantity(1)
                        .partSource("CUSTOMER_SUPPLIED")
                        .unitPrice(0L)
                        .partsWarrantyStatus("NONE")
                        .build());
        assertThat(legacyPart.orderLineId()).isNull();

        // Persistent Idempotency-Key replay returns saved record without re-claiming Commerce
        var idemFirst = bookingPartsService.recordPartsUsage(
                techActor,
                bookingId,
                new RecordPartsUsageRequest(
                        null, orderLineId, "Bo mạch", "PCB-01", 1, "PROVIDER_SUPPLIER",
                        300_000L, "NONE", null, null, null, null, null),
                "parts-idem-replay-123456");
        var idemReplay = bookingPartsService.recordPartsUsage(
                techActor,
                bookingId,
                new RecordPartsUsageRequest(
                        null, orderLineId, "Bo mạch", "PCB-01", 1, "PROVIDER_SUPPLIER",
                        300_000L, "NONE", null, null, null, null, null),
                "parts-idem-replay-123456");
        assertThat(idemReplay.id()).isEqualTo(idemFirst.id());
        verify(commerceGrpcClient, times(3))
                .claimPartsOrderLine(argThat(cmd ->
                        cmd != null
                                && orderLineId.equals(cmd.orderLineId())
                                && "cust-parts-1".equals(cmd.customerProfileId())
                                && deviceId.equals(cmd.targetDeviceId())
                                && bookingId.equals(cmd.bookingId())));

        // DB failure after Commerce claim compensates via releasePartsOrderLine
        UUID failingLineId = UUID.randomUUID();
        when(commerceGrpcClient.claimPartsOrderLine(argThat(cmd ->
                cmd != null && failingLineId.equals(cmd.orderLineId()) && cmd.quantity() == 1)))
                .thenReturn(ClaimPartsOrderLineResponse.newBuilder()
                        .setClaimed(true)
                        .setProductName("X".repeat(300))
                        .setRemainingQuantity(0)
                        .build());
        when(commerceGrpcClient.releasePartsOrderLine(argThat(cmd ->
                cmd != null && failingLineId.equals(cmd.orderLineId()) && "BOOKING_TX_FAILED".equals(cmd.reason()))))
                .thenReturn(ReleasePartsOrderLineResponse.newBuilder()
                        .setReleased(true).build());
        assertThatThrownBy(() -> bookingPartsService.recordPartsUsage(
                techActor,
                bookingId,
                new RecordPartsUsageRequest(
                        null, failingLineId, "Bo mạch", "PCB-01", 1, "PROVIDER_SUPPLIER",
                        300_000L, "NONE", null, null, null, null, null),
                "parts-rollback-key-123456"))
                .isInstanceOf(RuntimeException.class);
        verify(commerceGrpcClient, times(1))
                .releasePartsOrderLine(argThat(cmd ->
                        cmd != null
                                && failingLineId.equals(cmd.orderLineId())
                                && "BOOKING_TX_FAILED".equals(cmd.reason())));
    }
}
