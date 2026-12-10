package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homecare.booking.client.CommerceGrpcClientAdapter;
import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.dto.BookingDtos.BookingResponse;
import com.homecare.booking.dto.BookingDtos.CreateBookingRequest;
import com.homecare.booking.dto.BookingDtos.FreeRescheduleRequest;
import com.homecare.booking.dto.BookingDtos.OfferDecisionRequest;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.EtagSupport;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.provider.v1.VerifyOfferingResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.UUID;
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
    void idempotentClientRequestIdOfferAcceptDeclineExpiryAndFreeReschedule() {
        Instant start = Instant.now().plus(6, ChronoUnit.HOURS);
        String clientReqId = "req-" + UUID.randomUUID();

        when(providerGrpcClient.allocateTechnician(
                any(), anyString(), any(), eq(serviceId), anyString(), any(), any(), eq(providerId), anyBoolean()))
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
        assertThat(first.assignmentStatus()).isEqualTo("OFFERED");
        assertThat(first.technicianCommitted()).isFalse();
        assertThat(first.assignmentGeneration()).isEqualTo(1L);
        verify(providerGrpcClient, times(1)).allocateTechnician(
                any(), anyString(), any(), eq(serviceId), anyString(), any(), any(), eq(providerId), anyBoolean());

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
                any(), eq(Set.of(tech1Id)), anyString(), any()))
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
                any(), anyString(), any(), eq(serviceId), anyString(), any(), any(), eq(providerId), anyBoolean()))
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
                any(), any(), anyString(), any()))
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
                any(), anyString(), eq(created.id()), eq(serviceId), anyString(), eq(newStart), any(), eq(providerId), anyBoolean()))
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
}
