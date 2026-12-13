package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homecare.booking.client.CommerceGrpcClientAdapter;
import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.dto.BookingDtos.BookingResponse;
import com.homecare.booking.dto.BookingDtos.CreateBookingRequest;
import com.homecare.booking.dto.BookingDtos.CreateWorkUpdateRequest;
import com.homecare.booking.dto.BookingDtos.FreeRescheduleRequest;
import com.homecare.booking.dto.BookingDtos.OfferDecisionRequest;
import com.homecare.booking.dto.BookingExecutionDtos.ResumeFromPartsRequest;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.EtagSupport;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.provider.v1.GetBookingAllocationResponse;
import com.homecare.provider.v1.VerifyOfferingResponse;
import com.homecare.provider.v1.ReleaseBookingResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:booking_offer_lifecycle_test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.task.scheduling.enabled=false",
        "spring.rabbitmq.listener.simple.auto-startup=false"
})
class BookingOfferLifecycleAndRescheduleTest {

    @Autowired BookingLifecycleService service;
    @Autowired BookingExecutionService executionService;
    @Autowired BookingAssignmentOfferWorker offerWorker;
    @Autowired BookingRepository bookingRepository;
    @Autowired BookingOutboxEventRepository outboxRepository;

    @MockitoBean ProviderGrpcClientAdapter providerGrpcClient;
    @MockitoBean HouseholdVerificationClient householdVerificationClient;
    @MockitoBean CommerceGrpcClientAdapter commerceGrpcClient;
    @MockitoBean RabbitTemplate rabbitTemplate;

    private final UUID serviceId = UUID.randomUUID();
    private final UUID providerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private final UUID tech1Id = UUID.randomUUID();
    private final UUID tech2Id = UUID.randomUUID();

    @BeforeEach
    void setup() {
        when(providerGrpcClient.releaseBooking(any(), any(), anyString(), anyLong()))
                .thenReturn(ReleaseBookingResponse.newBuilder().setReleased(true).setStatus("RELEASED").build());
        MarketplaceBookingTestFixtures.stubSavedAddressAndCoverage(
                householdVerificationClient, providerGrpcClient);
        when(householdVerificationClient.verifyDeviceOrFallback(any(), anyString(), any()))
                .thenReturn("AC");
        when(providerGrpcClient.verifyOffering(serviceId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setProviderId(providerId.toString())
                        .setName("Vệ sinh AC")
                        .setBasePrice(200_000L)
                        .setActive(true)
                        .setCategory("AC")
                        .setEstimatedDurationMinutes(60)
                        .build());
    }

    private ActorContext techActor(String profileId) {
        return new ActorContext(
                profileId, AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_TECHNICIAN), Set.of(),
                Set.of(), Set.of());
    }

    private ActorContext customerActor(String profileId) {
        return new ActorContext(
                profileId, AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_CUSTOMER), Set.of(),
                Set.of(), Set.of(RbacConstants.PERM_BOOKING_READ));
    }

    @Test
    void offeredTechnicianCannotImplicitlyCommitByStartingWork() {
        var booking = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID()).requesterProfileId("customer-guard").serviceId(serviceId)
                .providerId(providerId).deviceType("AC").serviceName("AC")
                .preferredStart(Instant.now().plusSeconds(3600)).preferredEnd(Instant.now().plusSeconds(7200))
                .address("Test address").status("ASSIGNED").allocationStatus("ALLOCATED")
                .assignmentStatus("OFFERED").assignmentGeneration(1L)
                .assignedTechnicianId(tech1Id).assignedTechnicianProfileId("tech-guard")
                .createdAt(Instant.now()).updatedAt(Instant.now()).build());
        assertThatThrownBy(() -> service.appendWorkUpdate(
                techActor("tech-guard"), booking.getId(), EtagSupport.format(booking.getVersion()),
                new CreateWorkUpdateRequest("STARTED", "Start")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode").isEqualTo("BOOKING_INVALID_STATE");
        var unchanged = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(unchanged.getAssignmentStatus()).isEqualTo("OFFERED");
        assertThat(unchanged.getStatus()).isEqualTo("ASSIGNED");
    }

    @Test
    void idempotentClientRequestIdOfferAcceptDeclineExpiryAndFreeReschedule() {
        Instant start = Instant.now().plus(6, ChronoUnit.HOURS);
        String clientReqId = "req-" + UUID.randomUUID();

        when(providerGrpcClient.allocateTechnician(
                any(), anyString(), any(), eq(serviceId), anyString(), any(), any(), eq(providerId), anyBoolean(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(tech1Id.toString())
                        .setTechnicianProfileId("tech-1-sub")
                        .setTechnicianName("KTV Một")
                        .setProviderId(providerId.toString())
                        .setAssignmentStatus("OFFERED")
                        .setAssignmentGeneration(1L)
                        .setOfferExpiresAtIso(Instant.now().plus(15, ChronoUnit.MINUTES).toString())
                        .build());

        var req = CreateBookingRequest.builder()
                .serviceId(serviceId)
                .deviceType("AC")
                .preferredStart(start)
                .serviceAddressId(UUID.randomUUID())
                .address("123 Lê Lợi, Q1")
                .clientRequestId(clientReqId)
                .build();

        BookingResponse first = service.createBooking("cust-offer-1", req);
        BookingResponse duplicate = service.createBooking("cust-offer-1", req);
        assertThat(duplicate.id()).isEqualTo(first.id());
        var changedRequest = CreateBookingRequest.builder().serviceId(serviceId).deviceType("AC")
                .preferredStart(start.plusSeconds(1800)).serviceAddressId(req.serviceAddressId())
                .address(req.address()).clientRequestId(clientReqId).build();
        assertThatThrownBy(() -> service.createBooking("cust-offer-1", changedRequest))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode").isEqualTo("VALIDATION_FAILED");
        assertThat(first.assignmentStatus()).isEqualTo("OFFERED");
        assertThat(first.technicianCommitted()).isFalse();
        assertThat(first.assignmentGeneration()).isEqualTo(1L);
        verify(providerGrpcClient, times(1)).allocateTechnician(
                any(), anyString(), any(), eq(serviceId), anyString(), any(), any(), eq(providerId), anyBoolean(), org.mockito.ArgumentMatchers.any());

        // Stale generation reject on accept
        assertThatThrownBy(() -> service.acceptBookingOffer(
                techActor("tech-1-sub"), first.id(),
                new OfferDecisionRequest(99L, null), EtagSupport.format(first.version())))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("STALE_ASSIGNMENT_GENERATION");

        // Decline -> auto-reassign to tech2 (OFFERED, generation 2)
        when(providerGrpcClient.reassignBookingAuto(
                eq(first.id()), eq(serviceId), anyString(), any(), any(), eq(providerId),
                any(), eq(Set.of(tech1Id)), anyString(), any(), anyLong()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(tech2Id.toString())
                        .setTechnicianProfileId("tech-2-sub")
                        .setTechnicianName("KTV Hai")
                        .setProviderId(providerId.toString())
                        .setAssignmentStatus("OFFERED")
                        .setAssignmentGeneration(2L)
                        .setOfferExpiresAtIso(Instant.now().plus(15, ChronoUnit.MINUTES).toString())
                        .build());

        BookingResponse reassigned = service.declineBookingOffer(
                techActor("tech-1-sub"), first.id(),
                new OfferDecisionRequest(1L, "Đang bận ca trước"),
                EtagSupport.format(first.version()));
        assertThat(reassigned.assignmentStatus()).isEqualTo("OFFERED");
        assertThat(reassigned.assignmentGeneration()).isEqualTo(2L);
        assertThat(reassigned.assignedTechnicianId()).isEqualTo(tech2Id);
        assertThat(reassigned.technicianCommitted()).isFalse();

        // Accept by tech2 commits the assignment
        when(providerGrpcClient.commitBookingAllocation(first.id(), tech2Id, 2L))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(tech2Id.toString())
                        .setProviderId(providerId.toString())
                        .setAssignmentStatus("COMMITTED")
                        .setAssignmentGeneration(2L)
                        .build());

        BookingResponse committed = service.acceptBookingOffer(
                techActor("tech-2-sub"), first.id(),
                new OfferDecisionRequest(2L, null),
                EtagSupport.format(reassigned.version()));
        assertThat(committed.assignmentStatus()).isEqualTo("COMMITTED");
        assertThat(committed.technicianCommitted()).isTrue();
    }

    @Test
    void expiredOfferSweepBecomesUnfulfillableAndCustomerUsesFreeRescheduleWithoutConsumingQuota() {
        Instant start = Instant.now().plus(8, ChronoUnit.HOURS);
        when(providerGrpcClient.allocateTechnician(
                any(), anyString(), any(), eq(serviceId), anyString(), any(), any(), eq(providerId), anyBoolean(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(tech1Id.toString())
                        .setTechnicianProfileId("tech-exp-1")
                        .setTechnicianName("KTV Hết hạn")
                        .setProviderId(providerId.toString())
                        .setAssignmentStatus("OFFERED")
                        .setAssignmentGeneration(1L)
                        .setOfferExpiresAtIso(Instant.now().minusSeconds(30).toString())
                        .build());

        BookingResponse created = service.createBooking(
                "cust-exp-1",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceType("AC")
                        .preferredStart(start)
                        .address("45 Nguyễn Huệ, Q1")
                        .build()));

        // No replacement found on worker sweep -> UNFULFILLABLE
        when(providerGrpcClient.reassignBookingAuto(
                eq(created.id()), any(), anyString(), any(), any(), eq(providerId),
                any(), any(), anyString(), any(), anyLong()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(false)
                        .setOutcomeStatus("INFEASIBLE")
                        .setFailureReason("NO_AVAILABLE_TECHNICIAN")
                        .build());

        offerWorker.sweepExpiredOffers();

        var unfulfillable = bookingRepository.findById(created.id()).orElseThrow();
        assertThat(unfulfillable.getStatus()).isEqualTo("REQUESTED");
        assertThat(unfulfillable.getAssignmentStatus()).isEqualTo("UNFULFILLABLE");
        assertThat(unfulfillable.getAssignedTechnicianId()).isNull();
        assertThat(unfulfillable.getAssignedTechnicianName()).isNull();
        assertThat(outboxRepository.findAll())
                .anyMatch(evt -> DomainEventContracts.BOOKING_UNFULFILLABLE.equals(evt.getEventType()));

        // Free reschedule succeeds without incrementing rescheduleCount
        Instant newStart = start.plus(1, ChronoUnit.DAYS);
        when(providerGrpcClient.allocateTechnician(
                any(), anyString(), eq(created.id()), eq(serviceId), anyString(), eq(newStart), any(), eq(providerId), anyBoolean(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(tech2Id.toString())
                        .setTechnicianProfileId("tech-new-2")
                        .setTechnicianName("KTV Mới")
                        .setProviderId(providerId.toString())
                        .setAssignmentStatus("OFFERED")
                        .setAssignmentGeneration(1L)
                        .setOfferExpiresAtIso(Instant.now().plus(15, ChronoUnit.MINUTES).toString())
                        .build());

        BookingResponse rescheduled = service.freeRescheduleUnfulfillable(
                customerActor("cust-exp-1"),
                created.id(),
                new FreeRescheduleRequest(newStart, newStart.plus(1, ChronoUnit.HOURS), "Chọn khung giờ rảnh mới"),
                EtagSupport.format(unfulfillable.getVersion()));
        assertThat(rescheduled.status()).isEqualTo("ASSIGNED");
        assertThat(rescheduled.assignmentStatus()).isEqualTo("OFFERED");
        assertThat(rescheduled.rescheduleCount()).isEqualTo(0);
        assertThat(rescheduled.assignedTechnicianId()).isEqualTo(tech2Id);
    }

    @Test
    void definitiveProviderCommitRejectionResetsCommittingBackToAllocated() {
        var booking = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID()).requesterProfileId("cust-commit-rej").serviceId(serviceId)
                .providerId(providerId).deviceType("AC").serviceName("Vệ sinh AC")
                .preferredStart(Instant.now().plus(2, ChronoUnit.DAYS))
                .preferredEnd(Instant.now().plus(2, ChronoUnit.DAYS).plus(1, ChronoUnit.HOURS))
                .address("45 Nguyễn Huệ, Q1").status("ASSIGNED").allocationStatus("ALLOCATED")
                .assignmentStatus("OFFERED").assignmentGeneration(1L)
                .offerExpiresAt(Instant.now().plus(15, ChronoUnit.MINUTES))
                .assignedTechnicianId(tech1Id).assignedTechnicianProfileId("tech-commit-rej")
                .assignedTechnicianName("KTV 1")
                .createdAt(Instant.now()).updatedAt(Instant.now()).build());

        when(providerGrpcClient.commitBookingAllocation(booking.getId(), tech1Id, 1L))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(false)
                        .setFailureReason("STALE_ASSIGNMENT_GENERATION")
                        .build());

        assertThatThrownBy(() -> service.acceptBookingOffer(
                techActor("tech-commit-rej"),
                booking.getId(),
                new OfferDecisionRequest(1L, "Accept"),
                EtagSupport.format(booking.getVersion())))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode").isEqualTo("STALE_ASSIGNMENT_GENERATION");

        BookingEntity updated = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(updated.getAllocationStatus()).isEqualTo("ALLOCATED");
        assertThat(updated.getAssignmentStatus()).isEqualTo("OFFERED");
    }

    @Test
    void reconcilesReassigningFromProviderSnapshotWhenReleaseSeesNewerGeneration() {
        Instant past = Instant.now().minusSeconds(60);
        var booking = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID()).requesterProfileId("cust-reconcile").serviceId(serviceId)
                .providerId(providerId).deviceType("AC").serviceName("Vệ sinh AC")
                .preferredStart(Instant.now().plus(3, ChronoUnit.HOURS))
                .preferredEnd(Instant.now().plus(4, ChronoUnit.HOURS))
                .address("45 Nguyễn Huệ, Q1").status("ASSIGNED").allocationStatus("REASSIGNING")
                .assignmentStatus("REASSIGNING").assignmentGeneration(2L)
                .reassignmentReason("KTV từ chối")
                .offerExpiresAt(past)
                .assignedTechnicianId(tech1Id).assignedTechnicianProfileId("tech-old")
                .assignedTechnicianName("KTV Cũ")
                .createdAt(past.minusSeconds(60)).updatedAt(past.minusSeconds(60)).build());

        when(providerGrpcClient.reassignBookingAuto(
                eq(booking.getId()), any(), any(), any(), any(), eq(providerId),
                any(), any(), any(), any(), eq(2L)))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(false)
                        .setOutcomeStatus("INFEASIBLE")
                        .setFailureReason("NO_AVAILABLE_TECHNICIAN")
                        .build());
        when(providerGrpcClient.releaseBooking(eq(booking.getId()), any(), eq("REASSIGN_UNFULFILLABLE"), eq(2L)))
                .thenReturn(ReleaseBookingResponse.newBuilder()
                        .setReleased(false)
                        .setStatus("STALE_ASSIGNMENT_GENERATION")
                        .build());
        when(providerGrpcClient.getBookingAllocation(booking.getId()))
                .thenReturn(GetBookingAllocationResponse.newBuilder()
                        .setFound(true)
                        .setBookingId(booking.getId().toString())
                        .setTechnicianId(tech2Id.toString())
                        .setTechnicianProfileId("tech-winner")
                        .setTechnicianName("KTV Mới")
                        .setProviderId(providerId.toString())
                        .setStatus("ALLOCATED")
                        .setAssignmentStatus("COMMITTED")
                        .setAssignmentGeneration(3L)
                        .build());

        service.recoverAssignment(booking.getId(), 2L);

        BookingEntity reconciled = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(reconciled.getStatus()).isEqualTo("ASSIGNED");
        assertThat(reconciled.getAllocationStatus()).isEqualTo("ALLOCATED");
        assertThat(reconciled.getAssignmentStatus()).isEqualTo("COMMITTED");
        assertThat(reconciled.getAssignmentGeneration()).isEqualTo(3L);
        assertThat(reconciled.getAssignedTechnicianId()).isEqualTo(tech2Id);
        assertThat(reconciled.getAssignedTechnicianProfileId()).isEqualTo("tech-winner");
        assertThat(reconciled.getAssignmentCommittedAt()).isNotNull();
    }

    @Test
    void resumeFromWaitingForPartsSyncsProviderForcedCommit() {
        var booking = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID()).requesterProfileId("cust-resume").serviceId(serviceId)
                .providerId(providerId).deviceType("AC").serviceName("Vệ sinh AC")
                .preferredStart(Instant.now().plus(1, ChronoUnit.DAYS))
                .preferredEnd(Instant.now().plus(1, ChronoUnit.DAYS).plus(1, ChronoUnit.HOURS))
                .address("45 Nguyễn Huệ, Q1").status("WAITING_FOR_PARTS").allocationStatus("UNALLOCATED")
                .assignmentStatus("OFFERED").assignmentGeneration(1L)
                .assignedTechnicianId(tech1Id).assignedTechnicianProfileId("tech-old")
                .assignedTechnicianName("KTV Cũ")
                .createdAt(Instant.now()).updatedAt(Instant.now()).build());

        when(providerGrpcClient.assignTechnician(
                any(), eq(booking.getId()), eq(serviceId), anyString(), any(), any(), eq(providerId), eq(tech2Id), eq(true)))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(tech2Id.toString())
                        .setTechnicianProfileId("tech-2-prof")
                        .setTechnicianName("KTV 2")
                        .setProviderId(providerId.toString())
                        .setAssignmentStatus("COMMITTED")
                        .setAssignmentGeneration(2L)
                        .build());

        ActorContext orgAdmin = new ActorContext(
                "org-mgr-1", AccessMode.ORGANIZATION, providerId,
                Set.of(RbacConstants.ROLE_CUSTOMER), Set.of(),
                Set.of("ORG_OWNER"), Set.of(RbacConstants.PERM_BOOKING_DISPATCH, RbacConstants.PERM_BOOKING_READ));

        BookingResponse resumed = executionService.resumeFromWaitingForParts(
                orgAdmin,
                booking.getId(),
                EtagSupport.format(booking.getVersion()),
                new ResumeFromPartsRequest(tech2Id, "tech-2-prof", "KTV 2", "Có linh kiện"));

        assertThat(resumed.status()).isEqualTo("IN_PROGRESS");
        assertThat(resumed.assignmentStatus()).isEqualTo("COMMITTED");
        assertThat(resumed.assignmentGeneration()).isEqualTo(2L);
        assertThat(resumed.assignedTechnicianId()).isEqualTo(tech2Id);
        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getAssignmentCommittedAt()).isNotNull();
        verify(providerGrpcClient).assignTechnician(
                any(), eq(booking.getId()), eq(serviceId), anyString(), any(), any(), eq(providerId), eq(tech2Id), eq(true));
    }

    @Test
    void emergencyLeaveReassignsActiveAssignedBookingAndMarksUnfulfillableWhenNoAlternate() {
        Instant start = Instant.now().plus(6, ChronoUnit.HOURS);
        Instant end = start.plus(1, ChronoUnit.HOURS);
        var booking = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID()).requesterProfileId("cust-emg-leave").serviceId(serviceId)
                .providerId(providerId).deviceType("AC").serviceName("Vệ sinh AC")
                .preferredStart(start).preferredEnd(end)
                .address("45 Nguyễn Huệ, Q1").status("ASSIGNED").allocationStatus("ALLOCATED")
                .assignmentStatus("COMMITTED").assignmentGeneration(1L)
                .assignedTechnicianId(tech1Id).assignedTechnicianProfileId("tech-sick")
                .assignedTechnicianName("KTV 1")
                .createdAt(Instant.now()).updatedAt(Instant.now()).build());

        when(providerGrpcClient.reassignBookingAuto(
                eq(booking.getId()), any(), any(), any(), any(), eq(providerId),
                any(), eq(Set.of(tech1Id)), any(), any(), eq(2L)))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(tech2Id.toString())
                        .setTechnicianProfileId("tech-backup")
                        .setTechnicianName("KTV Dự Phòng")
                        .setProviderId(providerId.toString())
                        .setAssignmentStatus("OFFERED")
                        .setAssignmentGeneration(2L)
                        .setOfferExpiresAtIso(Instant.now().plus(15, ChronoUnit.MINUTES).toString())
                        .build());

        service.handleTechnicianEmergencyLeave(booking.getId(), tech1Id, "Ốm đột xuất", java.util.List.of(), null, null);

        BookingEntity reassigned = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(reassigned.getStatus()).isEqualTo("ASSIGNED");
        assertThat(reassigned.getAssignmentStatus()).isEqualTo("OFFERED");
        assertThat(reassigned.getAssignmentGeneration()).isEqualTo(2L);
        assertThat(reassigned.getAssignedTechnicianId()).isEqualTo(tech2Id);
        assertThat(reassigned.getDeclinedTechnicianIds()).contains(tech1Id.toString());

        // Second emergency leave with no replacement left -> UNFULFILLABLE + notification outbox event
        when(providerGrpcClient.reassignBookingAuto(
                eq(booking.getId()), any(), any(), any(), any(), eq(providerId),
                any(), eq(Set.of(tech1Id, tech2Id)), any(), any(), eq(3L)))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(false)
                        .setOutcomeStatus("INFEASIBLE")
                        .setFailureReason("NO_AVAILABLE_TECHNICIAN")
                        .build());

        service.handleTechnicianEmergencyLeave(booking.getId(), tech2Id, "Sự cố giao thông", java.util.List.of(), null, null);

        BookingEntity unfulfillable = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(unfulfillable.getStatus()).isEqualTo("REQUESTED");
        assertThat(unfulfillable.getAssignmentStatus()).isEqualTo("UNFULFILLABLE");
        assertThat(unfulfillable.getAssignedTechnicianId()).isNull();
        assertThat(outboxRepository.findAll())
                .anyMatch(e -> DomainEventContracts.BOOKING_UNFULFILLABLE.equals(e.getEventType())
                        && booking.getId().equals(e.getAggregateId()));
    }

    @Test
    void providerDispatchStaffAndAdminCannotAcceptTechnicianOffer() {
        var booking = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID()).requesterProfileId("cust-offer-rbac").serviceId(serviceId)
                .providerId(providerId).deviceType("AC").serviceName("Vệ sinh AC")
                .preferredStart(Instant.now().plus(4, ChronoUnit.HOURS))
                .preferredEnd(Instant.now().plus(5, ChronoUnit.HOURS))
                .address("123 Lê Lợi, Q1").status("ASSIGNED").allocationStatus("ALLOCATED")
                .assignmentStatus("OFFERED").assignmentGeneration(1L)
                .offerExpiresAt(Instant.now().plus(15, ChronoUnit.MINUTES))
                .assignedTechnicianId(tech1Id).assignedTechnicianProfileId("assigned-tech-1")
                .assignedTechnicianName("KTV 1")
                .createdAt(Instant.now()).updatedAt(Instant.now()).build());

        ActorContext dispatcher = new ActorContext(
                "dispatcher-staff-1", AccessMode.ORGANIZATION, providerId,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of("ORG_STAFF"), Set.of(RbacConstants.PERM_BOOKING_DISPATCH, RbacConstants.PERM_BOOKING_READ));
        ActorContext globalAdmin = new ActorContext(
                "admin-1", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_ADMIN), Set.of(), Set.of(), Set.of());

        assertThatThrownBy(() -> service.acceptBookingOffer(
                dispatcher, booking.getId(), new OfferDecisionRequest(1L, null),
                EtagSupport.format(booking.getVersion())))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode").isEqualTo("RESOURCE_FORBIDDEN");
        assertThatThrownBy(() -> service.acceptBookingOffer(
                globalAdmin, booking.getId(), new OfferDecisionRequest(1L, null),
                EtagSupport.format(booking.getVersion())))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode").isEqualTo("RESOURCE_FORBIDDEN");

        BookingEntity unchanged = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(unchanged.getAssignmentStatus()).isEqualTo("OFFERED");
        assertThat(unchanged.getAssignmentCommittedAt()).isNull();
    }

    @Test
    void idempotentRetryNormalizesPurposeAndAddressAndRejectsOverlengthClientRequestId() {
        Instant start = Instant.now().plus(6, ChronoUnit.HOURS);
        UUID addressId = UUID.randomUUID();
        String clientReqId = "req-norm-" + UUID.randomUUID();

        when(providerGrpcClient.allocateTechnician(
                any(), anyString(), any(), eq(serviceId), anyString(), any(), any(), eq(providerId), anyBoolean(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(tech1Id.toString())
                        .setTechnicianProfileId("tech-norm-1")
                        .setTechnicianName("KTV Norm")
                        .setProviderId(providerId.toString())
                        .setAssignmentStatus("OFFERED")
                        .setAssignmentGeneration(1L)
                        .setOfferExpiresAtIso(Instant.now().plus(15, ChronoUnit.MINUTES).toString())
                        .build());

        BookingResponse first = service.createBooking("cust-norm-1", CreateBookingRequest.builder()
                .serviceId(serviceId)
                .deviceType("AC")
                .preferredStart(start)
                .serviceAddressId(addressId)
                .address("123 Lê Lợi, Q1")
                .purpose(null)
                .clientRequestId(clientReqId)
                .build());

        BookingResponse retried = service.createBooking("cust-norm-1", CreateBookingRequest.builder()
                .serviceId(serviceId)
                .deviceType("AC")
                .preferredStart(start)
                .serviceAddressId(addressId)
                .address("  123 Lê Lợi, Q1  ")
                .purpose(" repair ")
                .clientRequestId(" " + clientReqId + " ")
                .build());
        assertThat(retried.id()).isEqualTo(first.id());

        var overlengthReq = CreateBookingRequest.builder()
                .serviceId(serviceId)
                .deviceType("AC")
                .preferredStart(start)
                .serviceAddressId(addressId)
                .address("123 Lê Lợi, Q1")
                .clientRequestId("x".repeat(129))
                .build();
        assertThatThrownBy(() -> service.createBooking("cust-norm-1", overlengthReq))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode").isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void plannedAssignmentCannotBeAcceptedOrDeclinedBeforeOfferDispatch() {
        var booking = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID()).requesterProfileId("cust-planned-guard").serviceId(serviceId)
                .providerId(providerId).deviceType("AC").serviceName("Vệ sinh AC")
                .preferredStart(Instant.now().plus(2, ChronoUnit.DAYS))
                .preferredEnd(Instant.now().plus(2, ChronoUnit.DAYS).plus(1, ChronoUnit.HOURS))
                .address("123 Lê Lợi, Q1").status("ASSIGNED").allocationStatus("ALLOCATED")
                .assignmentStatus("PLANNED").assignmentGeneration(1L)
                .assignedTechnicianId(tech1Id).assignedTechnicianProfileId("tech-planned-1")
                .assignedTechnicianName("KTV Planned")
                .createdAt(Instant.now()).updatedAt(Instant.now()).build());

        assertThatThrownBy(() -> service.acceptBookingOffer(
                techActor("tech-planned-1"), booking.getId(),
                new OfferDecisionRequest(1L, null), EtagSupport.format(booking.getVersion())))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode").isEqualTo("BOOKING_INVALID_STATE");
        assertThatThrownBy(() -> service.declineBookingOffer(
                techActor("tech-planned-1"), booking.getId(),
                new OfferDecisionRequest(1L, "Không nhận"), EtagSupport.format(booking.getVersion())))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode").isEqualTo("BOOKING_INVALID_STATE");

        verify(providerGrpcClient, never()).commitBookingAllocation(any(), any(), anyLong());
        BookingEntity unchanged = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(unchanged.getAssignmentStatus()).isEqualTo("PLANNED");
        assertThat(unchanged.getAllocationStatus()).isEqualTo("ALLOCATED");
    }

    @Test
    void acceptOfferAndEmergencyLeaveRaceDeferCommitAndReassignBooking() throws Exception {
        Instant start = Instant.now().plus(8, ChronoUnit.HOURS);
        Instant end = start.plus(1, ChronoUnit.HOURS);
        var booking = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID()).requesterProfileId("cust-emg-race").serviceId(serviceId)
                .providerId(providerId).deviceType("AC").serviceName("Vệ sinh AC")
                .preferredStart(start).preferredEnd(end)
                .address("45 Nguyễn Huệ, Q1").status("ASSIGNED").allocationStatus("ALLOCATED")
                .assignmentStatus("OFFERED").assignmentGeneration(1L)
                .offerExpiresAt(Instant.now().plus(15, ChronoUnit.MINUTES))
                .assignedTechnicianId(tech1Id).assignedTechnicianProfileId("tech-emg-race-1")
                .assignedTechnicianName("KTV 1")
                .createdAt(Instant.now()).updatedAt(Instant.now()).build());

        CountDownLatch enteredCommit = new CountDownLatch(1);
        CountDownLatch releaseCommit = new CountDownLatch(1);
        when(providerGrpcClient.commitBookingAllocation(booking.getId(), tech1Id, 1L))
                .thenAnswer(inv -> {
                    enteredCommit.countDown();
                    assertThat(releaseCommit.await(10, TimeUnit.SECONDS)).isTrue();
                    return AllocateTechnicianResponse.newBuilder()
                            .setAllocated(false)
                            .setFailureReason("TECHNICIAN_UNAVAILABLE_ON_EMERGENCY_LEAVE")
                            .build();
                });
        when(providerGrpcClient.reassignBookingAuto(
                eq(booking.getId()), any(), any(), any(), any(), eq(providerId),
                any(), eq(Set.of(tech1Id)), any(), any(), eq(2L)))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(tech2Id.toString())
                        .setTechnicianProfileId("tech-backup-race")
                        .setTechnicianName("KTV Dự Phòng")
                        .setProviderId(providerId.toString())
                        .setAssignmentStatus("OFFERED")
                        .setAssignmentGeneration(2L)
                        .setOfferExpiresAtIso(Instant.now().plus(15, ChronoUnit.MINUTES).toString())
                        .build());

        try (var pool = Executors.newFixedThreadPool(2)) {
            var acceptFuture = pool.submit(() -> service.acceptBookingOffer(
                    techActor("tech-emg-race-1"), booking.getId(),
                    new OfferDecisionRequest(1L, null), EtagSupport.format(booking.getVersion())));
            try {
                assertThat(enteredCommit.await(10, TimeUnit.SECONDS)).isTrue();
                service.handleTechnicianEmergencyLeave(booking.getId(), tech1Id, "Ốm đột xuất", java.util.List.of(), null, null);
            } finally {
                releaseCommit.countDown();
            }
            assertThatThrownBy(() -> acceptFuture.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(DomainException.class);
        }

        BookingEntity afterRace = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(afterRace.getStatus()).isEqualTo("ASSIGNED");
        assertThat(afterRace.getAllocationStatus()).isEqualTo("ALLOCATED");
        assertThat(afterRace.getAssignmentStatus()).isEqualTo("OFFERED");
        assertThat(afterRace.getAssignmentGeneration()).isEqualTo(2L);
        assertThat(afterRace.getAssignedTechnicianId()).isEqualTo(tech2Id);
        assertThat(afterRace.getDeclinedTechnicianIds()).contains(tech1Id.toString());

        // Also verify crash-recovery path while COMMITTING with flagged emergency leave
        var crashed = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID()).requesterProfileId("cust-emg-crash").serviceId(serviceId)
                .providerId(providerId).deviceType("AC").serviceName("Vệ sinh AC")
                .preferredStart(start).preferredEnd(end)
                .address("45 Nguyễn Huệ, Q1").status("ASSIGNED").allocationStatus("COMMITTING")
                .assignmentStatus("OFFERED").assignmentGeneration(1L)
                .offerExpiresAt(Instant.now().plus(15, ChronoUnit.MINUTES))
                .assignedTechnicianId(tech1Id).assignedTechnicianProfileId("tech-emg-crash")
                .assignedTechnicianName("KTV Crash")
                .createdAt(Instant.now()).updatedAt(Instant.now().minusSeconds(60)).build());
        service.handleTechnicianEmergencyLeave(crashed.getId(), tech1Id, "Tai nạn giao thông", java.util.List.of(), null, null);
        when(providerGrpcClient.getBookingAllocation(crashed.getId())).thenReturn(
                GetBookingAllocationResponse.newBuilder()
                        .setFound(true)
                        .setTechnicianId(tech1Id.toString())
                        .setAssignmentGeneration(1L)
                        .setAssignmentStatus("COMMITTED")
                        .build());
        when(providerGrpcClient.reassignBookingAuto(
                eq(crashed.getId()), any(), any(), any(), any(), eq(providerId),
                any(), eq(Set.of(tech1Id)), any(), any(), eq(2L)))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(tech2Id.toString())
                        .setTechnicianProfileId("tech-crash-backup")
                        .setTechnicianName("KTV Thay Thế")
                        .setProviderId(providerId.toString())
                        .setAssignmentStatus("OFFERED")
                        .setAssignmentGeneration(2L)
                        .setOfferExpiresAtIso(Instant.now().plus(15, ChronoUnit.MINUTES).toString())
                        .build());

        service.recoverAssignment(crashed.getId(), 1L);

        BookingEntity recovered = bookingRepository.findById(crashed.getId()).orElseThrow();
        assertThat(recovered.getAssignedTechnicianId()).isEqualTo(tech2Id);
        assertThat(recovered.getAssignmentGeneration()).isEqualTo(2L);
        assertThat(recovered.getAssignmentStatus()).isEqualTo("OFFERED");
        assertThat(recovered.getAssignmentCommittedAt()).isNull();
    }

    @Autowired ProviderGovernanceConsumer governance;

    @Test
    void emergencyOnlyInPreparationBufferReassignsCommittedJobOnce() throws Exception {
        Instant start = Instant.now().plus(6, ChronoUnit.HOURS);
        var job = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID()).requesterProfileId("buffer").serviceId(serviceId)
                .providerId(providerId).deviceType("AC").serviceName("AC")
                .preferredStart(start).preferredEnd(start.plusSeconds(3600))
                .address("Test").status("ASSIGNED").allocationStatus("ALLOCATED")
                .assignmentStatus("COMMITTED").assignmentGeneration(1L)
                .assignedTechnicianId(tech1Id).assignedTechnicianProfileId("tech-buffer")
                .createdAt(Instant.now()).updatedAt(Instant.now()).build());
        String event = """
                {"eventType":"%s","data":{"technicianId":"%s",
                "unavailableWindows":[{"startsAt":"%s","endsAt":"%s"}],
                "affectedBookings":[{"bookingId":"%s","assignmentGeneration":1,
                "effectiveStartsAt":"%s","effectiveEndsAt":"%s"}]}}
                """.formatted(DomainEventContracts.TECHNICIAN_EMERGENCY_LEAVE, tech1Id,
                start.minusSeconds(600), start.minusSeconds(120), job.getId(), start.minusSeconds(900), start.plusSeconds(3600));
        governance.onGovernanceEvent(event);
        governance.onGovernanceEvent(event);
        var saved = bookingRepository.findById(job.getId()).orElseThrow();
        assertThat(saved.getAssignmentGeneration()).isEqualTo(2L);
        assertThat(saved.getAssignmentStatus()).isEqualTo("REASSIGNING");
    }

    @Test
    void staleEmergencyLeaveEventSkippedWhenRescheduledOutOfWindowOrGenerationMoved() {
        Instant dec15Start = Instant.parse("2026-12-15T02:00:00Z");
        Instant dec15LeaveStart = Instant.parse("2026-12-14T17:00:00Z");
        Instant dec15LeaveEnd = Instant.parse("2026-12-15T17:00:00Z");
        Instant dec17Start = Instant.parse("2026-12-17T02:00:00Z");
        Instant dec17End = dec17Start.plus(1, ChronoUnit.HOURS);

        var rescheduled = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID()).requesterProfileId("cust-emg-stale").serviceId(serviceId)
                .providerId(providerId).deviceType("AC").serviceName("Vệ sinh AC")
                .preferredStart(dec17Start).preferredEnd(dec17End)
                .address("123 Lê Lợi").status("ASSIGNED").allocationStatus("ALLOCATED")
                .assignmentStatus("OFFERED").assignmentGeneration(1L)
                .assignedTechnicianId(tech1Id).assignedTechnicianProfileId("tech-emg-stale")
                .createdAt(Instant.now()).updatedAt(Instant.now()).build());

        // Redelivered Dec 15 event does not overlap Dec 17 booking -> skipped
        service.handleTechnicianEmergencyLeave(
                rescheduled.getId(), tech1Id, "Nghỉ ngày 15/12",
                List.of(new BookingLifecycleService.EmergencyLeaveWindow(dec15LeaveStart, dec15LeaveEnd)),
                1L, null);
        assertThat(bookingRepository.findById(rescheduled.getId()).orElseThrow().getAssignmentStatus())
                .isEqualTo("OFFERED");

        // Overlapping window with stale generation (event gen=1, booking gen=2) -> skipped
        var newerGenBooking = bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID()).requesterProfileId("cust-emg-gen").serviceId(serviceId)
                .providerId(providerId).deviceType("AC").serviceName("Vệ sinh AC")
                .preferredStart(dec15Start).preferredEnd(dec15Start.plus(1, ChronoUnit.HOURS))
                .address("123 Lê Lợi").status("ASSIGNED").allocationStatus("ALLOCATED")
                .assignmentStatus("COMMITTED").assignmentGeneration(2L)
                .assignedTechnicianId(tech1Id).assignedTechnicianProfileId("tech-emg-gen")
                .createdAt(Instant.now()).updatedAt(Instant.now()).build());

        service.handleTechnicianEmergencyLeave(
                newerGenBooking.getId(), tech1Id, "Nghỉ cũ gen 1",
                List.of(new BookingLifecycleService.EmergencyLeaveWindow(dec15LeaveStart, dec15LeaveEnd)),
                1L, null);
        BookingEntity untouched = bookingRepository.findById(newerGenBooking.getId()).orElseThrow();
        assertThat(untouched.getAssignmentStatus()).isEqualTo("COMMITTED");
        assertThat(untouched.getAssignmentGeneration()).isEqualTo(2L);
    }
}
