package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.dto.BookingDtos.ApproveExtraCostRequest;
import com.homecare.booking.dto.BookingDtos.BookingResponse;
import com.homecare.booking.dto.BookingDtos.CreateBookingRequest;
import com.homecare.booking.dto.BookingDtos.CreateWorkUpdateRequest;
import com.homecare.booking.dto.BookingDtos.WorkEvidenceResponse;
import com.homecare.booking.dto.BookingExecutionDtos.ResumeFromPartsRequest;
import com.homecare.booking.entity.AssignmentAttemptEntity;
import com.homecare.booking.entity.AssignmentStatus;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.BookingStatus;
import com.homecare.booking.exception.BookingErrorCode;
import com.homecare.booking.repository.AssignmentAttemptRepository;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.booking.repository.BookingPartsRequestRepository;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.booking.repository.QuotationRepository;
import com.homecare.booking.repository.WorkEvidenceRepository;
import com.homecare.booking.repository.WorkUpdateRepository;
import com.homecare.booking.security.BookingAccessPolicy;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.OrgRolePermissionMapper;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.EtagSupport;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.provider.v1.GetBookingAllocationResponse;
import com.homecare.provider.v1.VerifyOfferingResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import com.homecare.booking.dto.BookingExecutionDtos;

@SpringBootTest
@ActiveProfiles("test")
class BookingReassignmentAndEvidenceTest {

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
    private BookingOutboxEventRepository outboxRepository;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private WorkEvidenceRepository workEvidenceRepository;

    @Autowired
    private WorkUpdateRepository workUpdateRepository;

    @Autowired
    private QuotationRepository quotationRepository;

    @Autowired
    private WorkEvidenceStoragePort workEvidenceStorage;

    @Autowired
    private BookingAccessPolicy accessPolicy;

    @Autowired
    private ObjectProvider<BookingPartsRequestRepository> partsRequestRepositoryProvider;

    @Autowired
    private ObjectProvider<AssignmentAttemptRepository> attemptRepositoryProvider;

    @Autowired
    private AssignmentAttemptRepository attemptRepository;

    @Autowired
    private AssignmentCompensationRecoveryWorker recoveryWorker;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoBean
    private ProviderGrpcClientAdapter providerGrpcClient;

    @MockitoBean
    private HouseholdVerificationClient householdVerificationClient;

    @Test
    void reassignsAssignedBookingAndRejectsSameTechnician() {
        UUID serviceId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID tech1 = UUID.randomUUID();
        UUID tech2 = UUID.randomUUID();
        String tech1Profile = "tech-1-" + UUID.randomUUID();
        String tech2Profile = "tech-2-" + UUID.randomUUID();

        when(providerGrpcClient.verifyOffering(serviceId)).thenReturn(
                VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setProviderId(providerId.toString())
                        .setName("Sửa điều hòa")
                        .setCategory("HVAC")
                        .setBasePrice(300_000L)
                        .setEstimatedDurationMinutes(60)
                        .setActive(true)
                        .build());

        when(providerGrpcClient.allocateTechnician(any(), any(), any(), eq(serviceId), any(), any(), any(), any(), eq(true), ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(tech1.toString())
                        .setTechnicianProfileId(tech1Profile)
                        .setTechnicianName("Thợ Một")
                        .setProviderId(providerId.toString())
                        .build());

        Instant start = Instant.now().plus(2, ChronoUnit.HOURS);
        BookingResponse created = service.createBooking(
                "cust-1",
                "Khách A",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceType("AC")
                        .preferredStart(start)
                        .preferredEnd(start.plus(1, ChronoUnit.HOURS))
                        .address("123 Lê Lợi")
                        .notes("Test")
                        .build()));
        assertThat(created.status()).isEqualTo("ASSIGNED");

        ActorContext dispatcher = new ActorContext(
                "dispatcher-1",
                AccessMode.ORGANIZATION,
                providerId,
                Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(),
                Set.of(RbacConstants.ORG_ROLE_ADMIN),
                OrgRolePermissionMapper.permissionsFor(RbacConstants.ORG_ROLE_ADMIN));

        // Same technician -> 409 CONFLICT
        assertThatThrownBy(() -> service.assignTechnician(
                dispatcher, "Dispatcher", created.id(), tech1, "test", EtagSupport.format(created.version())))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).status()).isEqualTo(HttpStatus.CONFLICT));

        when(providerGrpcClient.reassignTechnician(
                        any(), eq(created.id()), eq(tech2), eq(providerId), any(), eq(serviceId), any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(false)
                        .setFailureReason("TECHNICIAN_QUALIFICATION_REQUIRED")
                        .build())
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(tech2.toString())
                        .setTechnicianProfileId(tech2Profile)
                        .setTechnicianName("Thợ Hai")
                        .setProviderId(providerId.toString())
                        .build());

        assertThatThrownBy(() -> service.assignTechnician(
                dispatcher, "Dispatcher", created.id(), tech2, "Thợ chưa đạt chứng chỉ", EtagSupport.format(created.version())))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("chứng chỉ chuyên môn bắt buộc");

        Long latestVersion = service.getBooking(dispatcher, created.id()).version();
        BookingResponse reassigned = service.assignTechnician(
                dispatcher, "Dispatcher", created.id(), tech2, "Thợ 1 bận đột xuất", EtagSupport.format(latestVersion));
        assertThat(reassigned.assignedTechnicianId()).isEqualTo(tech2);
        assertThat(reassigned.assignedTechnicianName()).isEqualTo("Thợ Hai");
        assertThat(outboxRepository.findAll())
                .anySatisfy(ev -> assertThat(ev.getEventType()).isEqualTo(DomainEventContracts.BOOKING_REASSIGNED));
    }

    @Test
    void workEvidenceAndExtraCostApprovalGateCompletion() {
        UUID serviceId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID tech1 = UUID.randomUUID();
        String techProfile = "tech-ev-" + UUID.randomUUID();

        when(providerGrpcClient.verifyOffering(serviceId)).thenReturn(
                VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setProviderId(providerId.toString())
                        .setName("Bảo trì máy giặt")
                        .setCategory("APPLIANCE")
                        .setBasePrice(200_000L)
                        .setEstimatedDurationMinutes(60)
                        .setActive(true)
                        .build());

        when(providerGrpcClient.allocateTechnician(any(), any(), any(), eq(serviceId), any(), any(), any(), any(), eq(true), ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(tech1.toString())
                        .setTechnicianProfileId(techProfile)
                        .setTechnicianName("Thợ Minh")
                        .setProviderId(providerId.toString())
                        .setAssignmentStatus(AssignmentStatus.COMMITTED.name())
                        .build());

        Instant start = Instant.now().plus(3, ChronoUnit.HOURS);
        BookingResponse created = service.createBooking(
                "cust-ev-1",
                "Khách B",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceType("WASHER")
                        .preferredStart(start)
                        .preferredEnd(start.plus(1, ChronoUnit.HOURS))
                        .address("456 Nguyễn Huệ")
                        .build()));

        ActorContext techActor = new ActorContext(
                techProfile, AccessMode.PERSONAL, null, Set.of(RbacConstants.ROLE_TECHNICIAN), Set.of(), Set.of(), Set.of());
        ActorContext custActor = new ActorContext(
                "cust-ev-1", AccessMode.PERSONAL, null, Set.of(RbacConstants.ROLE_CUSTOMER), Set.of(), Set.of(), Set.of());

        WorkEvidenceResponse ev = executionService.uploadWorkEvidence(
                techActor, created.id(), "photo.png", "image/png", new byte[]{1, 2, 3, 4});
        assertThat(ev.id()).isNotNull();

        BookingResponse diagnosed = service.appendWorkUpdate(
                techActor,
                created.id(),
                EtagSupport.format(created.version()),
                CreateWorkUpdateRequest.builder()
                        .kind("DIAGNOSED")
                        .note("Thay van cấp nước")
                        .extraCost(150_000L)
                        .evidenceIds(List.of(ev.id()))
                        .build());
        UUID updateId = diagnosed.workUpdates().getFirst().id();
        assertThat(diagnosed.workUpdates().getFirst().extraCostStatus()).isEqualTo("PENDING_APPROVAL");
        assertThat(diagnosed.workUpdates().getFirst().evidence()).hasSize(1);
        assertThat(diagnosed.workUpdates().getFirst().evidence().getFirst().signedUrl()).isNotBlank();

        // Cannot complete while extraCost is pending approval
        assertThatThrownBy(() -> executionService.submitCompletionForAcceptance(
                techActor, created.id(), EtagSupport.format(diagnosed.version()),
                new BookingExecutionDtos.SubmitCompletionRequest("Xong", List.of(ev.id()))))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).status()).isEqualTo(HttpStatus.CONFLICT));

        BookingResponse approved = service.approveExtraCost(
                custActor, created.id(), updateId, new ApproveExtraCostRequest(true, "Đồng ý"),
                EtagSupport.format(diagnosed.version()));
        assertThat(approved.quotedPrice()).isEqualTo(350_000L);
        assertThat(approved.workUpdates().getFirst().extraCostStatus()).isEqualTo("APPROVED");

        BookingResponse completed = executionService.submitCompletionForAcceptance(
                techActor, created.id(), EtagSupport.format(approved.version()),
                new BookingExecutionDtos.SubmitCompletionRequest("Hoàn tất", List.of(ev.id())));
        assertThat(completed.status()).isEqualTo("COMPLETED_PENDING_ACCEPTANCE");
    }

    @Test
    void reassignSameOrgTechnicianRejectsMissingProviderOrClientWithoutMarkingCommitted() {
        UUID oldTechId = UUID.randomUUID();
        UUID newTechId = UUID.randomUUID();
        BookingEntity noProvider = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID())
                .requesterProfileId("cust-no-prov")
                .serviceId(UUID.randomUUID())
                .serviceName("Sửa tủ lạnh")
                .providerId(null)
                .assignedTechnicianId(oldTechId)
                .assignedTechnicianProfileId("tech-old")
                .assignedTechnicianName("Thợ Cũ")
                .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                .preferredEnd(Instant.now().plus(3, ChronoUnit.HOURS))
                .address("123 Lê Lợi")
                .status(BookingStatus.WAITING_FOR_PARTS.name())
                .allocationStatus("UNALLOCATED")
                .assignmentStatus(AssignmentStatus.UNASSIGNED.name())
                .assignmentGeneration(0L)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build());

        ActorContext globalAdmin = new ActorContext(
                "admin-no-prov", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_ADMIN), Set.of(), Set.of(), Set.of());
        assertThatThrownBy(() -> executionService.reassignSameOrgTechnician(
                globalAdmin, noProvider.getId(), EtagSupport.format(noProvider.getVersion()),
                new ResumeFromPartsRequest(newTechId, "tech-new", "Thợ Mới", "Chuyển thợ")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(BookingErrorCode.REASSIGNMENT_UNAVAILABLE.name());

        BookingEntity persisted = bookingRepository.findById(noProvider.getId()).orElseThrow();
        assertThat(persisted.getAllocationStatus()).isEqualTo("UNALLOCATED");
        assertThat(persisted.getAssignmentStatus()).isEqualTo(AssignmentStatus.UNASSIGNED.name());
        assertThat(persisted.getAssignedTechnicianId()).isEqualTo(oldTechId);

        UUID providerId = UUID.randomUUID();
        BookingEntity withProvider = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID())
                .requesterProfileId("cust-no-client")
                .serviceId(UUID.randomUUID())
                .serviceName("Sửa máy giặt")
                .providerId(providerId)
                .assignedTechnicianId(oldTechId)
                .assignedTechnicianProfileId("tech-old")
                .assignedTechnicianName("Thợ Cũ")
                .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                .preferredEnd(Instant.now().plus(3, ChronoUnit.HOURS))
                .address("123 Lê Lợi")
                .status(BookingStatus.IN_PROGRESS.name())
                .allocationStatus("UNALLOCATED")
                .assignmentStatus(AssignmentStatus.UNASSIGNED.name())
                .assignmentGeneration(0L)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build());

        @SuppressWarnings("unchecked")
        ObjectProvider<ProviderGrpcClientAdapter> emptyClientProvider = mock(ObjectProvider.class);
        when(emptyClientProvider.getIfAvailable()).thenReturn(null);
        BookingExecutionService serviceWithoutClient = new BookingExecutionService(
                bookingRepository,
                workEvidenceRepository,
                workUpdateRepository,
                quotationRepository,
                workEvidenceStorage,
                accessPolicy,
                service,
                emptyClientProvider,
                partsRequestRepositoryProvider,
                attemptRepositoryProvider,
                transactionManager);
        ActorContext dispatcher = new ActorContext(
                "dispatcher-no-client", AccessMode.ORGANIZATION, providerId,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_ADMIN), OrgRolePermissionMapper.permissionsFor(RbacConstants.ORG_ROLE_ADMIN));
        assertThatThrownBy(() -> serviceWithoutClient.reassignSameOrgTechnician(
                dispatcher, withProvider.getId(), EtagSupport.format(withProvider.getVersion()),
                new ResumeFromPartsRequest(newTechId, "tech-new", "Thợ Mới", "Chuyển thợ")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(BookingErrorCode.REASSIGNMENT_UNAVAILABLE.name());

        BookingEntity unchanged = bookingRepository.findById(withProvider.getId()).orElseThrow();
        assertThat(unchanged.getAllocationStatus()).isEqualTo("UNALLOCATED");
        assertThat(unchanged.getAssignmentStatus()).isEqualTo(AssignmentStatus.UNASSIGNED.name());
        assertThat(unchanged.getAssignedTechnicianId()).isEqualTo(oldTechId);
    }

    @Test
    void reassignSameOrgTechnicianCompensatesExistingProviderAllocationWhenFinalUpdateFails() {
        UUID providerId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID oldTechId = UUID.randomUUID();
        UUID newTechId = UUID.randomUUID();
        UUID initialOpId = UUID.randomUUID();
        BookingEntity booking = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID())
                .requesterProfileId("cust-sync-race")
                .serviceId(serviceId)
                .serviceName("Sửa điều hòa")
                .deviceType("AC")
                .providerId(providerId)
                .assignedTechnicianId(oldTechId)
                .assignedTechnicianProfileId("tech-old")
                .assignedTechnicianName("Thợ Cũ")
                .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                .preferredEnd(Instant.now().plus(3, ChronoUnit.HOURS))
                .address("789 Điện Biên Phủ")
                .status(BookingStatus.IN_PROGRESS.name())
                .allocationStatus("ALLOCATED")
                .assignmentStatus(AssignmentStatus.COMMITTED.name())
                .assignmentGeneration(1L)
                .activeAllocationOperationId(initialOpId)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build());

        ActorContext dispatcher = new ActorContext(
                "dispatcher-race", AccessMode.ORGANIZATION, providerId,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_ADMIN), OrgRolePermissionMapper.permissionsFor(RbacConstants.ORG_ROLE_ADMIN));
        String initialEtag = EtagSupport.format(booking.getVersion());

        // Provider reassign succeeds to newTechId, while concurrently Booking version advances.
        when(providerGrpcClient.reassignTechnician(
                any(), eq(booking.getId()), eq(newTechId), eq(providerId),
                any(), eq(serviceId), eq("AC"), eq(true)))
                .thenAnswer(invocation -> {
                    BookingEntity concurrent = bookingRepository.findById(booking.getId()).orElseThrow();
                    concurrent.setNotes("Concurrent edit bumped version");
                    concurrent.setUpdatedAt(Instant.now());
                    bookingRepository.saveAndFlush(concurrent);
                    return AllocateTechnicianResponse.newBuilder()
                            .setAllocated(true)
                            .setTechnicianId(newTechId.toString())
                            .setTechnicianProfileId("tech-new")
                            .setTechnicianName("Thợ Mới")
                            .setProviderId(providerId.toString())
                            .setAssignmentStatus(AssignmentStatus.COMMITTED.name())
                            .setAssignmentGeneration(2L)
                            .build();
                });

        when(providerGrpcClient.reassignTechnician(
                any(), eq(booking.getId()), eq(oldTechId), eq(providerId),
                eq("SAME_ORG_REASSIGN_CONFLICT_ROLLBACK"), eq(serviceId), eq("AC"), eq(true)))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(oldTechId.toString())
                        .setTechnicianProfileId("tech-old")
                        .setTechnicianName("Thợ Cũ")
                        .setProviderId(providerId.toString())
                        .setAssignmentStatus(AssignmentStatus.COMMITTED.name())
                        .setAssignmentGeneration(3L)
                        .build());

        assertThatThrownBy(() -> executionService.reassignSameOrgTechnician(
                dispatcher, booking.getId(), initialEtag,
                new ResumeFromPartsRequest(newTechId, "tech-new", "Thợ Mới", "Chuyển thợ")))
                .isInstanceOf(EtagSupport.PreconditionException.class);

        verify(providerGrpcClient).reassignTechnician(
                any(), eq(booking.getId()), eq(oldTechId), eq(providerId),
                eq("SAME_ORG_REASSIGN_CONFLICT_ROLLBACK"), eq(serviceId), eq("AC"), eq(true));

        BookingEntity finalBooking = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(finalBooking.getAssignedTechnicianId()).isEqualTo(oldTechId);
        assertThat(finalBooking.getAssignmentGeneration()).isEqualTo(3L);
        assertThat(finalBooking.getActiveAllocationOperationId()).isNotEqualTo(initialOpId);
    }

    @Test
    void sameOrgCrashAfterProviderCommitRecoversFromPreRpcAttempt() {
        UUID providerId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID oldTechId = UUID.randomUUID();
        UUID newTechId = UUID.randomUUID();
        UUID initialOpId = UUID.randomUUID();
        BookingEntity booking = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID())
                .requesterProfileId("cust-sync-recovery")
                .serviceId(serviceId)
                .serviceName("Sửa điều hòa")
                .deviceType("AC")
                .providerId(providerId)
                .assignedTechnicianId(oldTechId)
                .assignedTechnicianProfileId("tech-old")
                .assignedTechnicianName("Thợ Cũ")
                .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                .preferredEnd(Instant.now().plus(3, ChronoUnit.HOURS))
                .address("789 Điện Biên Phủ")
                .status(BookingStatus.IN_PROGRESS.name())
                .allocationStatus("ALLOCATED")
                .assignmentStatus(AssignmentStatus.COMMITTED.name())
                .assignmentGeneration(1L)
                .activeAllocationOperationId(initialOpId)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build());

        ActorContext dispatcher = new ActorContext(
                "dispatcher-recovery", AccessMode.ORGANIZATION, providerId,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_ADMIN), OrgRolePermissionMapper.permissionsFor(RbacConstants.ORG_ROLE_ADMIN));
        String initialEtag = EtagSupport.format(booking.getVersion());

        when(providerGrpcClient.reassignTechnician(
                any(), eq(booking.getId()), eq(newTechId), eq(providerId),
                any(), eq(serviceId), eq("AC"), eq(true)))
                .thenAnswer(call -> {
                    UUID operation = call.getArgument(0);
                    when(providerGrpcClient.getBookingAllocation(booking.getId())).thenReturn(
                            GetBookingAllocationResponse.newBuilder().setFound(true)
                                    .setOperationId(operation.toString()).setTechnicianId(newTechId.toString())
                                    .setTechnicianProfileId("tech-new").setTechnicianName("New")
                                    .setAssignmentGeneration(2L).setAssignmentStatus("COMMITTED").build());
                    throw new AssertionError("process terminated before TX2");
                });
        assertThatThrownBy(() -> executionService.reassignSameOrgTechnician(
                dispatcher, booking.getId(), initialEtag,
                new ResumeFromPartsRequest(newTechId, "tech-new", "New", "Replace")))
                .isInstanceOf(AssertionError.class).hasMessage("process terminated before TX2");
        var attempt = attemptRepository.findAll().stream()
                .filter(a -> booking.getId().equals(a.getBookingId())).findFirst().orElseThrow();
        UUID opId = attempt.getOperationId();
        attempt.setLeaseUntil(Instant.now().minusSeconds(1));
        attempt.setNextAttemptAt(Instant.now().minusSeconds(1));
        attemptRepository.saveAndFlush(attempt);
        recoveryWorker.recoverPendingAttempts();
        recoveryWorker.recoverPendingAttempts();
        assertThat(attemptRepository.findById(opId).orElseThrow().getStatus()).isEqualTo("ALLOCATED");
        BookingEntity reconciled = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(reconciled.getStatus()).isEqualTo(BookingStatus.IN_PROGRESS.name());
        assertThat(reconciled.getAllocationStatus()).isEqualTo("ALLOCATED");
        assertThat(reconciled.getAssignmentStatus()).isEqualTo(AssignmentStatus.COMMITTED.name());
        assertThat(reconciled.getAssignedTechnicianId()).isEqualTo(newTechId);
        assertThat(reconciled.getAssignmentGeneration()).isEqualTo(2L);
        assertThat(reconciled.getActiveAllocationOperationId()).isEqualTo(opId);
    }

    @Test
    void reassignSameOrgTechnicianDefersToRecoveryWorkerWhenRollbackFailsAndRestoresInvariants() {
        UUID providerId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID oldTechId = UUID.randomUUID();
        UUID newTechId = UUID.randomUUID();
        UUID initialOpId = UUID.randomUUID();
        BookingEntity booking = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID())
                .requesterProfileId("cust-sync-recovery")
                .serviceId(serviceId)
                .serviceName("Sửa điều hòa")
                .deviceType("AC")
                .providerId(providerId)
                .assignedTechnicianId(oldTechId)
                .assignedTechnicianProfileId("tech-old")
                .assignedTechnicianName("Thợ Cũ")
                .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                .preferredEnd(Instant.now().plus(3, ChronoUnit.HOURS))
                .address("789 Điện Biên Phủ")
                .status(BookingStatus.IN_PROGRESS.name())
                .allocationStatus("ALLOCATED")
                .assignmentStatus(AssignmentStatus.COMMITTED.name())
                .assignmentGeneration(1L)
                .activeAllocationOperationId(initialOpId)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build());

        ActorContext dispatcher = new ActorContext(
                "dispatcher-recovery", AccessMode.ORGANIZATION, providerId,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_ADMIN), OrgRolePermissionMapper.permissionsFor(RbacConstants.ORG_ROLE_ADMIN));
        String initialEtag = EtagSupport.format(booking.getVersion());

        when(providerGrpcClient.reassignTechnician(
                any(), eq(booking.getId()), eq(newTechId), eq(providerId),
                any(), eq(serviceId), eq("AC"), eq(true)))
                .thenAnswer(invocation -> {
                    BookingEntity concurrent = bookingRepository.findById(booking.getId()).orElseThrow();
                    concurrent.setNotes("Concurrent edit bumped version");
                    concurrent.setUpdatedAt(Instant.now());
                    bookingRepository.saveAndFlush(concurrent);
                    return AllocateTechnicianResponse.newBuilder()
                            .setAllocated(true)
                            .setTechnicianId(newTechId.toString())
                            .setTechnicianProfileId("tech-new")
                            .setTechnicianName("Thợ Mới")
                            .setProviderId(providerId.toString())
                            .setAssignmentStatus(AssignmentStatus.COMMITTED.name())
                            .setAssignmentGeneration(2L)
                            .build();
                });

        when(providerGrpcClient.reassignTechnician(
                any(), eq(booking.getId()), eq(oldTechId), eq(providerId),
                eq("SAME_ORG_REASSIGN_CONFLICT_ROLLBACK"), eq(serviceId), eq("AC"), eq(true)))
                .thenThrow(new IllegalStateException("Provider rollback unavailable"));

        assertThatThrownBy(() -> executionService.reassignSameOrgTechnician(
                dispatcher, booking.getId(), initialEtag,
                new ResumeFromPartsRequest(newTechId, "tech-new", "Thợ Mới", "Chuyển thợ")))
                .isInstanceOf(EtagSupport.PreconditionException.class);

        BookingEntity recovering = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(recovering.getAllocationStatus()).isEqualTo("RECONCILIATION_PENDING");
        UUID opId = attemptRepository.findAll().stream()
                .filter(a -> booking.getId().equals(a.getBookingId()))
                .findFirst().orElseThrow()
                .getOperationId();
        AssignmentAttemptEntity attempt = attemptRepository.findById(opId).orElseThrow();
        assertThat(attempt.getStatus()).isEqualTo("RECONCILIATION_PENDING");
        attempt.setNextAttemptAt(Instant.now().minusSeconds(1));
        attemptRepository.saveAndFlush(attempt);

        // A different operation can pick the same technician. Do not adopt its snapshot.
        when(providerGrpcClient.getBookingAllocation(booking.getId())).thenReturn(
                GetBookingAllocationResponse.newBuilder().setFound(true)
                        .setOperationId(UUID.randomUUID().toString()).setTechnicianId(newTechId.toString())
                        .setAssignmentGeneration(2L).setAssignmentStatus("COMMITTED").build());
        recoveryWorker.recoverPendingAttempts();
        var pending = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(pending.getAllocationStatus()).isEqualTo("RECONCILIATION_PENDING");
        assertThat(pending.getAssignedTechnicianId()).isEqualTo(oldTechId);
        assertThatThrownBy(() -> executionService.reassignSameOrgTechnician(
                dispatcher, booking.getId(), EtagSupport.format(pending.getVersion()),
                new ResumeFromPartsRequest(newTechId, "tech-new", "New", "Retry")))
                .isInstanceOf(DomainException.class);

        attempt = attemptRepository.findById(opId).orElseThrow();
        attempt.setLeaseUntil(Instant.now().minusSeconds(1));
        attempt.setNextAttemptAt(Instant.now().minusSeconds(1));
        attemptRepository.saveAndFlush(attempt);
        when(providerGrpcClient.getBookingAllocation(booking.getId())).thenReturn(
                GetBookingAllocationResponse.newBuilder()
                        .setFound(true).setOperationId(opId.toString())
                        .setBookingId(booking.getId().toString())
                        .setTechnicianId(newTechId.toString())
                        .setTechnicianProfileId("tech-new")
                        .setTechnicianName("Thợ Mới")
                        .setProviderId(providerId.toString())
                        .setStatus("ALLOCATED")
                        .setAssignmentStatus(AssignmentStatus.COMMITTED.name())
                        .setAssignmentGeneration(2L)
                        .build());

        recoveryWorker.recoverPendingAttempts();

        BookingEntity reconciled = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(reconciled.getStatus()).isEqualTo(BookingStatus.IN_PROGRESS.name());
        assertThat(reconciled.getAllocationStatus()).isEqualTo("ALLOCATED");
        assertThat(reconciled.getAssignmentStatus()).isEqualTo(AssignmentStatus.COMMITTED.name());
        assertThat(reconciled.getAssignedTechnicianId()).isEqualTo(newTechId);
        assertThat(reconciled.getAssignmentGeneration()).isEqualTo(2L);
        assertThat(reconciled.getActiveAllocationOperationId()).isEqualTo(opId);
    }
}
