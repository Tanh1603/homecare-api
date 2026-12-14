package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.dto.BookingDtos.CancelBookingRequest;
import com.homecare.booking.dto.BookingDtos.FreeRescheduleRequest;
import com.homecare.booking.dto.BookingDtos.OfferDecisionRequest;
import com.homecare.booking.entity.AssignmentAttemptEntity;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.exception.BookingErrorCode;
import com.homecare.booking.repository.AssignmentAttemptRepository;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.web.EtagSupport;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.provider.v1.GetBookingAllocationResponse;
import com.homecare.provider.v1.ReleaseBookingResponse;
import com.homecare.provider.v1.VerifyOfferingResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {
        "spring.task.scheduling.enabled=false", "spring.rabbitmq.listener.simple.auto-startup=false"
})
@Testcontainers
class BookingOfferConcurrencyPostgresIT {
    @Container @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");
    @Autowired BookingLifecycleService service;
    @Autowired BookingAssignmentOfferWorker worker;
    @Autowired AssignmentCompensationRecoveryWorker recoveryWorker;
    @Autowired BookingRepository bookings;
    @Autowired AssignmentAttemptRepository attempts;
    @Autowired BookingOutboxEventRepository outbox;
    @MockitoBean ProviderGrpcClientAdapter provider;

    private BookingEntity offered() {
        Instant now = Instant.now();
        return bookings.saveAndFlush(BookingEntity.builder().id(UUID.randomUUID())
                .requesterProfileId("offer-customer").serviceId(UUID.randomUUID()).serviceName("AC service")
                .providerId(UUID.randomUUID()).deviceType("AC").address("Test address")
                .preferredStart(now.plusSeconds(21600)).preferredEnd(now.plusSeconds(25200))
                .assignedTechnicianId(UUID.randomUUID()).assignedTechnicianProfileId("offer-tech")
                .status("ASSIGNED").allocationStatus("ALLOCATED").assignmentStatus("OFFERED")
                .assignmentGeneration(1L).offerExpiresAt(now.plusSeconds(60))
                .createdAt(now).updatedAt(now).build());
    }

    private ActorContext technician() {
        return new ActorContext("offer-tech", AccessMode.PERSONAL, null, Set.of("TECHNICIAN"),
                Set.of(), Set.of(), Set.of());
    }

    private AllocateTechnicianResponse committed(BookingEntity b) {
        return AllocateTechnicianResponse.newBuilder().setAllocated(true).setAssignmentStatus("COMMITTED")
                .setAssignmentGeneration(1).setTechnicianId(b.getAssignedTechnicianId().toString()).build();
    }

    @Test
    void acceptClaimExcludesConcurrentExpiryAndDeclineWithoutHoldingLockDuringRpc() throws Exception {
        BookingEntity booking = offered();
        CountDownLatch providerEntered = new CountDownLatch(1);
        CountDownLatch releaseProvider = new CountDownLatch(1);
        when(provider.commitBookingAllocation(booking.getId(), booking.getAssignedTechnicianId(), 1))
                .thenAnswer(invocation -> {
                    providerEntered.countDown();
                    assertThat(releaseProvider.await(10, TimeUnit.SECONDS)).isTrue();
                    return committed(booking);
                });
        try (var executor = Executors.newFixedThreadPool(2)) {
            var accepted = executor.submit(() -> service.acceptBookingOffer(technician(), booking.getId(),
                    new OfferDecisionRequest(1L, null), EtagSupport.format(booking.getVersion())));
            try {
                assertThat(providerEntered.await(10, TimeUnit.SECONDS)).isTrue();
                var claimed = bookings.findById(booking.getId()).orElseThrow();
                assertThat(claimed.getAllocationStatus()).isEqualTo("COMMITTING");
                claimed.setOfferExpiresAt(Instant.now().minusSeconds(1));
                claimed = bookings.saveAndFlush(claimed);
                String etag = EtagSupport.format(claimed.getVersion());
                var expiry = executor.submit(() -> service.handleExpiredOffer(booking.getId(), 1));
                expiry.get(5, TimeUnit.SECONDS);
                assertThatThrownBy(() -> service.declineBookingOffer(technician(), booking.getId(),
                        new OfferDecisionRequest(1L, "busy"), etag))
                        .isInstanceOf(DomainException.class)
                        .extracting("errorCode")
                        .isEqualTo(BookingErrorCode.BOOKING_INVALID_STATE.name());
            } finally {
                releaseProvider.countDown();
            }
            assertThat(accepted.get(10, TimeUnit.SECONDS).assignmentStatus()).isEqualTo("COMMITTED");
        }
        assertThat(bookings.findById(booking.getId()).orElseThrow().getAssignmentGeneration()).isEqualTo(1);
    }

    @Test
    void workerRecoversProviderCommitAfterResponseLossAndBookingCrash() {
        BookingEntity booking = offered();
        when(provider.commitBookingAllocation(booking.getId(), booking.getAssignedTechnicianId(), 1))
                .thenThrow(new IllegalStateException("response lost after Provider commit"));
        assertThatThrownBy(() -> service.acceptBookingOffer(technician(), booking.getId(),
                new OfferDecisionRequest(1L, null), EtagSupport.format(booking.getVersion())))
                .isInstanceOf(IllegalStateException.class);
        when(provider.getBookingAllocation(booking.getId())).thenReturn(GetBookingAllocationResponse.newBuilder()
                .setFound(true).setTechnicianId(booking.getAssignedTechnicianId().toString())
                .setAssignmentGeneration(1).setAssignmentStatus("COMMITTED").build());
        var pending = bookings.findById(booking.getId()).orElseThrow();
        assertThat(pending.getAllocationStatus()).isEqualTo("COMMITTING");
        pending.setUpdatedAt(Instant.now().minusSeconds(60));
        bookings.saveAndFlush(pending);
        worker.sweepExpiredOffers();
        worker.sweepExpiredOffers();
        var saved = bookings.findById(booking.getId()).orElseThrow();
        assertThat(saved.getAssignmentStatus()).isEqualTo("COMMITTED");
        assertThat(saved.getAllocationStatus()).isEqualTo("ALLOCATED");
    }

    @Test
    void emergencyAfterLostCommitReplyDoesNotPublishCommitForUnavailableTech() {
        BookingEntity booking = offered();
        when(provider.commitBookingAllocation(booking.getId(), booking.getAssignedTechnicianId(), 1))
                .thenThrow(new IllegalStateException("response lost after Provider commit"));
        assertThatThrownBy(() -> service.acceptBookingOffer(technician(), booking.getId(),
                new OfferDecisionRequest(1L, null), EtagSupport.format(booking.getVersion())))
                .isInstanceOf(IllegalStateException.class);
        when(provider.getBookingAllocation(booking.getId())).thenReturn(GetBookingAllocationResponse.newBuilder()
                .setFound(true).setTechnicianId(booking.getAssignedTechnicianId().toString())
                .setAssignmentGeneration(1).setAssignmentStatus("COMMITTED").build());
        service.handleTechnicianEmergencyLeave(booking.getId(), booking.getAssignedTechnicianId(), "Emergency leave", List.of(), null, null);
        when(provider.reassignBookingAuto(eq(booking.getId()), any(), anyString(), any(), any(), any(),
                any(), eq(Set.of(booking.getAssignedTechnicianId())), any(), any(), eq(2L)))
                .thenReturn(AllocateTechnicianResponse.newBuilder().setOutcomeStatus("UNKNOWN").build());
        var pending = bookings.findById(booking.getId()).orElseThrow();
        assertThat(pending.getAllocationStatus()).isEqualTo("COMMITTING");
        pending.setUpdatedAt(Instant.now().minusSeconds(60));
        bookings.saveAndFlush(pending);
        worker.sweepExpiredOffers();
        worker.sweepExpiredOffers();
        var saved = bookings.findById(booking.getId()).orElseThrow();
        assertThat(saved.getAssignmentGeneration()).isEqualTo(2);
        assertThat(saved.getAssignmentStatus()).isEqualTo("REASSIGNING");
        assertThat(outbox.findAll()).noneMatch(e -> booking.getId().equals(e.getAggregateId())
                && DomainEventContracts.BOOKING_OFFER_COMMITTED.equals(e.getEventType()));
    }

    @Test
    void reassignRecoveryRetriesSameGenerationAcrossTimeoutAndUnknown() {
        var booking = offered();
        booking.setAssignmentStatus("REASSIGNING");
        booking.setAllocationStatus("REASSIGNING");
        booking.setAssignmentGeneration(2L);
        bookings.saveAndFlush(booking);
        UUID replacement = UUID.randomUUID();
        when(provider.reassignBookingAuto(eq(booking.getId()), any(), anyString(), any(), any(), any(),
                any(), any(), any(), any(), eq(2L)))
                .thenThrow(new IllegalStateException("timeout"))
                .thenReturn(AllocateTechnicianResponse.newBuilder().setOutcomeStatus("UNKNOWN").build())
                .thenReturn(AllocateTechnicianResponse.newBuilder().setAllocated(true).setTechnicianId(replacement.toString())
                        .setAssignmentGeneration(2).setAssignmentStatus("OFFERED").build());
        for (int retry = 0; retry < 3; retry++) {
            var pending = bookings.findById(booking.getId()).orElseThrow();
            pending.setUpdatedAt(Instant.now().minusSeconds(60));
            bookings.saveAndFlush(pending);
            worker.sweepExpiredOffers();
        }
        var saved = bookings.findById(booking.getId()).orElseThrow();
        assertThat(saved.getAssignmentStatus()).isEqualTo("OFFERED");
        assertThat(saved.getAssignmentGeneration()).isEqualTo(2);
        assertThat(saved.getAssignedTechnicianId()).isEqualTo(replacement);
    }

    @Test
    void missedSwapRecoversPlannedAllocationAndStaleSnapshotCannotOverwriteIt() {
        var booking = offered();
        booking.setAssignmentStatus("PLANNED");
        bookings.saveAndFlush(booking);
        UUID replacement = UUID.randomUUID();
        when(provider.getBookingAllocation(booking.getId())).thenReturn(GetBookingAllocationResponse.newBuilder()
                .setFound(true).setTechnicianId(replacement.toString()).setAssignmentStatus("PLANNED")
                .setAssignmentGeneration(2).build());
        service.recoverAssignment(booking.getId(), 1);
        when(provider.getBookingAllocation(booking.getId())).thenReturn(GetBookingAllocationResponse.newBuilder()
                .setFound(true).setTechnicianId(booking.getAssignedTechnicianId().toString()).setAssignmentStatus("PLANNED")
                .setAssignmentGeneration(1).build());
        service.recoverAssignment(booking.getId(), 2);
        var saved = bookings.findById(booking.getId()).orElseThrow();
        assertThat(saved.getAssignedTechnicianId()).isEqualTo(replacement);
        assertThat(saved.getAssignmentGeneration()).isEqualTo(2);
    }

    @Test
    void freeRescheduleSynchronizesGenerationAcrossDeclineUnfulfillableAndAcceptAndEnforcesDuration() {
        BookingEntity booking = offered();
        UUID tech1 = booking.getAssignedTechnicianId();
        UUID tech2 = UUID.randomUUID();
        UUID providerId = booking.getProviderId();
        AtomicLong providerActiveGen = new AtomicLong(1L);
        AtomicReference<UUID> providerActiveTech = new AtomicReference<>(tech1);
        AtomicReference<String> providerActiveStatus = new AtomicReference<>("OFFERED");

        when(provider.verifyOffering(booking.getServiceId())).thenReturn(VerifyOfferingResponse.newBuilder()
                .setServiceId(booking.getServiceId().toString())
                .setProviderId(providerId.toString())
                .setActive(true)
                .setPriceType("FIXED")
                .setEstimatedDurationMinutes(60)
                .build());
        when(provider.reassignBookingAuto(eq(booking.getId()), any(), anyString(), any(), any(), any(),
                any(), any(), any(), any(), eq(2L)))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(false).setOutcomeStatus("INFEASIBLE").build());
        when(provider.releaseBooking(eq(booking.getId()), any(), eq("REASSIGN_UNFULFILLABLE"), eq(2L)))
                .thenAnswer(inv -> {
                    providerActiveTech.set(null);
                    providerActiveStatus.set("UNASSIGNED");
                    return ReleaseBookingResponse.newBuilder().setReleased(true).setStatus("RELEASED").build();
                });

        // 1. OFFERED -> DECLINED -> REASSIGNING -> UNFULFILLABLE
        var afterDecline = service.declineBookingOffer(
                technician(), booking.getId(), new OfferDecisionRequest(1L, "bận"), EtagSupport.format(booking.getVersion()));
        assertThat(afterDecline.status()).isEqualTo("REQUESTED");
        assertThat(afterDecline.assignmentStatus()).isEqualTo("UNFULFILLABLE");
        assertThat(afterDecline.assignmentGeneration()).isEqualTo(2L);

        // 2. FREE_RESCHEDULE -> Provider receives synchronized generation = 3 and enforces offering duration
        when(provider.allocateTechnician(any(), anyString(), eq(booking.getId()), eq(booking.getServiceId()),
                anyString(), any(), any(), eq(providerId), eq(true), ArgumentMatchers.any()))
                .thenAnswer(inv -> {
                    Instant pStart = inv.getArgument(5);
                    Instant pEnd = inv.getArgument(6);
                    // Authoritative FIXED offering duration (60m) must override wrong 180m end from client
                    assertThat(pEnd).isEqualTo(pStart.plus(60, ChronoUnit.MINUTES));
                    long gen = 3L;
                    providerActiveGen.set(gen);
                    providerActiveTech.set(tech2);
                    providerActiveStatus.set("OFFERED");
                    return AllocateTechnicianResponse.newBuilder()
                            .setAllocated(true)
                            .setTechnicianId(tech2.toString())
                            .setTechnicianProfileId("tech-2-resched")
                            .setTechnicianName("KTV 2")
                            .setProviderId(providerId.toString())
                            .setAssignmentStatus("OFFERED")
                            .setAssignmentGeneration(gen)
                            .setOfferExpiresAtIso(Instant.now().plus(15, ChronoUnit.MINUTES).toString())
                            .build();
                });
        when(provider.commitBookingAllocation(booking.getId(), tech2, 3L))
                .thenAnswer(inv -> {
                    long expected = inv.getArgument(2);
                    if (providerActiveGen.get() != expected || !tech2.equals(providerActiveTech.get())) {
                        return AllocateTechnicianResponse.newBuilder()
                                .setAllocated(false).setFailureReason("STALE_ASSIGNMENT_GENERATION").build();
                    }
                    providerActiveStatus.set("COMMITTED");
                    return AllocateTechnicianResponse.newBuilder()
                            .setAllocated(true).setTechnicianId(tech2.toString())
                            .setAssignmentStatus("COMMITTED").setAssignmentGeneration(providerActiveGen.get()).build();
                });

        ActorContext customer = new ActorContext("offer-customer", AccessMode.PERSONAL, null,
                Set.of("CUSTOMER"), Set.of(), Set.of(), Set.of());
        Instant newStart = Instant.now().plus(10, ChronoUnit.HOURS);
        var rescheduled = service.freeRescheduleUnfulfillable(
                customer, booking.getId(),
                new FreeRescheduleRequest(newStart, newStart.plus(180, ChronoUnit.MINUTES), "Chọn giờ mới"),
                EtagSupport.format(bookings.findById(booking.getId()).orElseThrow().getVersion()));
        assertThat(rescheduled.assignmentGeneration()).isEqualTo(providerActiveGen.get());
        assertThat(rescheduled.assignedTechnicianId()).isEqualTo(providerActiveTech.get());
        assertThat(rescheduled.assignmentStatus()).isEqualTo("OFFERED");
        assertThat(rescheduled.preferredEnd()).isEqualTo(newStart.plus(60, ChronoUnit.MINUTES));

        // 3. ACCEPTED: tech2 accepts using exact synchronized generation 3
        ActorContext tech2Actor = new ActorContext("tech-2-resched", AccessMode.PERSONAL, null,
                Set.of("TECHNICIAN"), Set.of(), Set.of(), Set.of());
        var accepted = service.acceptBookingOffer(
                tech2Actor, booking.getId(), new OfferDecisionRequest(3L, "Accept"),
                EtagSupport.format(rescheduled.version()));
        assertThat(accepted.assignmentStatus()).isEqualTo("COMMITTED");
        assertThat(accepted.assignmentGeneration()).isEqualTo(3L);
        assertThat(providerActiveStatus.get()).isEqualTo("COMMITTED");
        assertThat(providerActiveGen.get()).isEqualTo(3L);
        assertThat(providerActiveTech.get()).isEqualTo(accepted.assignedTechnicianId());
    }

    @Test
    void freeRescheduleRecoversAfterRpcTimeoutAndBlocksRetryAndCancelCompensates() throws Exception {
        // Part A: Timeout after Provider commit -> durable attempt recovered by worker, concurrent retry blocked
        Instant now = Instant.now();
        UUID tech2 = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        BookingEntity booking = bookings.saveAndFlush(BookingEntity.builder().id(UUID.randomUUID())
                .requesterProfileId("resched-cust").serviceId(serviceId).serviceName("AC service")
                .providerId(providerId).deviceType("AC").address("Test address")
                .preferredStart(now.plusSeconds(7200)).preferredEnd(now.plusSeconds(10800))
                .status("REQUESTED").allocationStatus("UNALLOCATED").assignmentStatus("UNFULFILLABLE")
                .assignmentGeneration(2L).createdAt(now).updatedAt(now).build());

        when(provider.verifyOffering(serviceId)).thenReturn(VerifyOfferingResponse.newBuilder()
                .setServiceId(serviceId.toString()).setProviderId(providerId.toString())
                .setActive(true).setPriceType("FIXED").setEstimatedDurationMinutes(60).build());

        AtomicReference<UUID> firstOpId = new AtomicReference<>();
        AtomicInteger callCount = new AtomicInteger();
        when(provider.allocateTechnician(any(), anyString(), eq(booking.getId()), eq(serviceId),
                anyString(), any(), any(), eq(providerId), eq(true), ArgumentMatchers.any()))
                .thenAnswer(inv -> {
                    firstOpId.compareAndSet(null, inv.getArgument(0));
                    if (callCount.incrementAndGet() == 1) {
                        throw new IllegalStateException("gRPC deadline exceeded after Provider commit");
                    }
                    // Idempotent replay with the exact same durable operationId
                    assertThat((UUID) inv.getArgument(0)).isEqualTo(firstOpId.get());
                    return AllocateTechnicianResponse.newBuilder()
                            .setAllocated(true).setTechnicianId(tech2.toString())
                            .setTechnicianProfileId("tech-2-rec").setTechnicianName("KTV 2")
                            .setProviderId(providerId.toString()).setAssignmentStatus("OFFERED")
                            .setAssignmentGeneration(3L)
                            .setOfferExpiresAtIso(Instant.now().plus(15, ChronoUnit.MINUTES).toString())
                            .build();
                });

        ActorContext customer = new ActorContext("resched-cust", AccessMode.PERSONAL, null,
                Set.of("CUSTOMER"), Set.of(), Set.of(), Set.of());
        Instant newStart = now.plus(12, ChronoUnit.HOURS);
        String etag = EtagSupport.format(booking.getVersion());
        assertThatThrownBy(() -> service.freeRescheduleUnfulfillable(
                customer, booking.getId(),
                new FreeRescheduleRequest(newStart, newStart.plus(1, ChronoUnit.HOURS), "Retry"),
                etag))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode").isEqualTo("ALLOCATION_UNKNOWN");

        var pending = bookings.findById(booking.getId()).orElseThrow();
        assertThat(pending.getAllocationStatus()).isEqualTo("RECONCILIATION_PENDING");
        assertThat(pending.getActiveAllocationOperationId()).isEqualTo(firstOpId.get());

        // Concurrent/duplicate retry while RECONCILIATION_PENDING must be rejected with CONFLICT (no 2nd opId!)
        assertThatThrownBy(() -> service.freeRescheduleUnfulfillable(
                customer, booking.getId(),
                new FreeRescheduleRequest(newStart, newStart.plus(1, ChronoUnit.HOURS), "Retry 2"),
                EtagSupport.format(pending.getVersion())))
                .isInstanceOf(DomainException.class);
        assertThat(attempts.findByBookingIdOrderByCreatedAtDesc(booking.getId())).hasSize(1);

        // Age nextAttemptAt so recoveryWorker picks it up and reconciles with Provider idempotently
        AssignmentAttemptEntity attempt = attempts.findById(firstOpId.get()).orElseThrow();
        attempt.setNextAttemptAt(Instant.now().minusSeconds(10));
        attempt.setLeaseUntil(Instant.now().minusSeconds(10));
        attempts.saveAndFlush(attempt);
        recoveryWorker.recoverPendingAttempts();

        var recovered = bookings.findById(booking.getId()).orElseThrow();
        assertThat(recovered.getStatus()).isEqualTo("ASSIGNED");
        assertThat(recovered.getAllocationStatus()).isEqualTo("ALLOCATED");
        assertThat(recovered.getAssignmentStatus()).isEqualTo("OFFERED");
        assertThat(recovered.getAssignmentGeneration()).isEqualTo(3L);
        assertThat(recovered.getAssignedTechnicianId()).isEqualTo(tech2);
        assertThat(outbox.findAll())
                .anyMatch(e -> DomainEventContracts.BOOKING_RESCHEDULE_CONFIRMED.equals(e.getEventType())
                        && booking.getId().equals(e.getAggregateId()));

        // Part B: Concurrent cancellation during in-flight free reschedule compensates Provider allocation
        BookingEntity booking2 = bookings.saveAndFlush(BookingEntity.builder().id(UUID.randomUUID())
                .requesterProfileId("resched-cust").serviceId(serviceId).serviceName("AC service")
                .providerId(providerId).deviceType("AC").address("Test address")
                .preferredStart(now.plusSeconds(7200)).preferredEnd(now.plusSeconds(10800))
                .status("REQUESTED").allocationStatus("UNALLOCATED").assignmentStatus("UNFULFILLABLE")
                .assignmentGeneration(2L).createdAt(now).updatedAt(now).build());

        CountDownLatch enteredRpc = new CountDownLatch(1);
        CountDownLatch releaseRpc = new CountDownLatch(1);
        AtomicReference<UUID> secondOpId = new AtomicReference<>();
        when(provider.allocateTechnician(any(), anyString(), eq(booking2.getId()), eq(serviceId),
                anyString(), any(), any(), eq(providerId), eq(true), ArgumentMatchers.any()))
                .thenAnswer(inv -> {
                    secondOpId.set(inv.getArgument(0));
                    enteredRpc.countDown();
                    assertThat(releaseRpc.await(10, TimeUnit.SECONDS)).isTrue();
                    return AllocateTechnicianResponse.newBuilder()
                            .setAllocated(true).setTechnicianId(tech2.toString())
                            .setTechnicianProfileId("tech-2-rec").setTechnicianName("KTV 2")
                            .setProviderId(providerId.toString()).setAssignmentStatus("OFFERED")
                            .setAssignmentGeneration(3L).build();
                });
        when(provider.releaseBooking(eq(booking2.getId()), any(), anyString()))
                .thenReturn(ReleaseBookingResponse.newBuilder().setReleased(true).setStatus("RELEASED").build());

        try (var pool = Executors.newFixedThreadPool(1)) {
            var reschedFuture = pool.submit(() -> service.freeRescheduleUnfulfillable(
                    customer, booking2.getId(),
                    new FreeRescheduleRequest(newStart, newStart.plus(1, ChronoUnit.HOURS), "Concurrent"),
                    EtagSupport.format(booking2.getVersion())));
            try {
                assertThat(enteredRpc.await(10, TimeUnit.SECONDS)).isTrue();
                var inFlight = bookings.findById(booking2.getId()).orElseThrow();
                service.cancelBooking(customer, booking2.getId(),
                        EtagSupport.format(inFlight.getVersion()), new CancelBookingRequest("Khách hủy"));
            } finally {
                releaseRpc.countDown();
            }
            assertThatThrownBy(() -> reschedFuture.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(DomainException.class);
        }
        var cancelled = bookings.findById(booking2.getId()).orElseThrow();
        assertThat(cancelled.getStatus()).isEqualTo("CANCELLED");
        assertThat(attempts.findById(secondOpId.get()).orElseThrow().getStatus()).isEqualTo("COMPENSATED");
    }
}
