package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.dto.BookingDtos.OfferDecisionRequest;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.web.EtagSupport;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.provider.v1.GetBookingAllocationResponse;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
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
    @Autowired BookingRepository bookings;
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
                        new OfferDecisionRequest(1L, "busy"), etag)).isInstanceOf(DomainException.class);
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
}
