package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import com.homecare.booking.entity.BookingOutboxEventEntity;
import com.homecare.booking.repository.BookingPartsUsageRepository;
import com.homecare.common.event.DomainEventContracts;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.HouseholdVerificationClient.ResolvedServiceAddress;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.dto.BookingDtos.CreateBookingRequest;
import com.homecare.booking.dto.BookingDtos.IssueMediaUrlResponse;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.provider.v1.VerifyOfferingResponse;
import com.homecare.common.error.DomainException;

@SpringBootTest
@Testcontainers
@TestPropertySource(properties = {
        "spring.task.scheduling.enabled=false",
        "homecare.outbox.relay-interval-ms=3600000",
        "spring.rabbitmq.listener.simple.auto-startup=false"
})
class BookingAuthorizationAndOutboxPostgresIT {
    @MockitoSpyBean BookingPartsUsageRepository usage;
    @MockitoBean RabbitTemplate broker;

    @Test
    void postgresAbortDuringClaimLookupMustCommitRetry(@Autowired JdbcTemplate jdbc,
            @Autowired BookingOutboxRelayWorker relay) {
        String op = UUID.randomUUID().toString();
        String type = DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY;
        var event = outboxRepository.saveAndFlush(BookingOutboxEventEntity.builder()
                .id(UUID.randomUUID()).aggregateType("Booking").aggregateId(UUID.randomUUID())
                .eventType(type).routingKey(type).status("PENDING").createdAt(Instant.now())
                .payloadJson("""
                        {"data":{"claimOperationId":"%s"}}
                        """.formatted(op)).build());
        doAnswer(call -> jdbc.queryForObject("select 1/0", Boolean.class))
                .when(usage).existsByClaimOperationId(op);
        relay.relayPendingEvents();
        verify(usage).existsByClaimOperationId(op);
        var stored = outboxRepository.findById(event.getId()).orElseThrow();
        assertThat(stored.getStatus()).isEqualTo("PENDING");
        assertThat(stored.getPublishedAt()).isNull();
        assertThat(stored.getRetryCount()).isOne();
        assertThat(stored.getNextAttemptAt()).isNotNull();
        verify(broker, never()).convertAndSend(anyString(), eq(type), anyString(),
                any(CorrelationData.class));
    }


    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Autowired
    BookingLifecycleService service;

    @Autowired
    BookingOutboxEventRepository outboxRepository;

    @MockitoBean
    ProviderGrpcClientAdapter providerGrpcClient;

    @MockitoBean
    HouseholdVerificationClient householdVerificationClient;

    @MockitoBean
    WorkEvidenceStoragePort workEvidenceStorage;

    @Test
    void enforcesPaginationIsolationAndSkipLockedOutboxOnPostgres() {
        UUID serviceId = UUID.randomUUID();
        when(householdVerificationClient.verifyDeviceOrFallback(any(), anyString(), anyString())).thenReturn("AC");
        when(providerGrpcClient.verifyOffering(serviceId)).thenReturn(VerifyOfferingResponse.newBuilder()
                .setServiceId(serviceId.toString()).setProviderId("11111111-1111-1111-1111-111111111111")
                .setName("AC Clean").setBasePrice(300_000L)
                .setActive(true).setCategory("AC").setEstimatedDurationMinutes(60).build());
        when(providerGrpcClient.verifyOffering(eq(serviceId), anyString(), anyString()))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString()).setProviderId("11111111-1111-1111-1111-111111111111")
                        .setName("AC Clean").setBasePrice(300_000L)
                        .setActive(true).setCategory("AC").setEstimatedDurationMinutes(60)
                        .setCoverageChecked(true).setCoverageMatched(true).build());
        when(providerGrpcClient.allocateTechnician(any(), anyString(), any(), any(), anyString(), any(), any(), any(),
                anyBoolean(), ArgumentMatchers.any()))
                .thenReturn(
                        AllocateTechnicianResponse.newBuilder()
                                .setAllocated(true)
                                .setProviderId("11111111-1111-1111-1111-111111111111")
                                .setTechnicianId(UUID.randomUUID().toString())
                                .setTechnicianProfileId("pg-tech-1")
                                .setTechnicianName("PG Tech")
                                .setAllocationId(UUID.randomUUID().toString())
                                .setAssignmentStatus("OFFERED")
                                .setAssignmentGeneration(1L)
                                .build());

        UUID addressA = UUID.randomUUID();
        UUID addressB = UUID.randomUUID();
        when(householdVerificationClient.resolveUserAddress(addressA, "pg-buyer-a"))
                .thenReturn(resolvedAddress(addressA));
        when(householdVerificationClient.resolveUserAddress(addressB, "pg-buyer-b"))
                .thenReturn(resolvedAddress(addressB));
        service.createBooking("pg-buyer-a", CreateBookingRequest.builder()
                .serviceId(serviceId)
                .deviceType("AC")
                .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                .address("Addr A")
                .bookingType("STANDARD")
                .serviceAddressId(addressA)
                .build());
        service.createBooking("pg-buyer-b", CreateBookingRequest.builder()
                .serviceId(serviceId)
                .deviceType("AC")
                .preferredStart(Instant.now().plus(3, ChronoUnit.HOURS))
                .address("Addr B")
                .bookingType("STANDARD")
                .serviceAddressId(addressB)
                .build());

        ActorContext buyerA = new ActorContext("pg-buyer-a", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_CUSTOMER), Set.of(), Set.of(), Set.of());
        var page = service.listBookingsPage(buyerA, 1, 20, null, null);
        assertThat(page.items()).hasSize(1);
        assertThat(page.pagination().totalItems()).isEqualTo(1);
        assertThat(outboxRepository.findPendingDueEvents(Instant.now().plusSeconds(60))).isNotEmpty();
    }

    @Test
    void linkedBookingMediaUrlRequiresBookingVisibilityAndMediaMembership() {
        UUID serviceId = UUID.randomUUID();
        UUID providerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID addressId = UUID.randomUUID();
        UUID mediaId = UUID.randomUUID();
        UUID unrelatedMediaId = UUID.randomUUID();
        when(householdVerificationClient.resolveUserAddress(addressId, "pg-media-owner"))
                .thenReturn(resolvedAddress(addressId));
        when(providerGrpcClient.verifyOffering(eq(serviceId), anyString(), anyString()))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString()).setProviderId(providerId.toString())
                        .setName("AC Clean").setBasePrice(300_000L).setActive(true).setCategory("AC")
                        .setEstimatedDurationMinutes(60).setCoverageChecked(true).setCoverageMatched(true).build());
        when(providerGrpcClient.allocateTechnician(any(), anyString(), any(), any(), anyString(), any(), any(), any(),
                anyBoolean(), ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setProviderId(providerId.toString())
                        .setTechnicianId(UUID.randomUUID().toString())
                        .setTechnicianProfileId("pg-tech-2")
                        .setTechnicianName("PG Tech 2")
                        .setAllocationId(UUID.randomUUID().toString())
                        .setAssignmentStatus("OFFERED")
                        .setAssignmentGeneration(1L)
                        .build());
        when(workEvidenceStorage.createSignedUrlForMedia(mediaId, null, null, 300))
                .thenReturn("https://signed.local/private/" + mediaId);

        Instant start = Instant.now().plus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS);
        var booking = service.createBooking("pg-media-owner", new CreateBookingRequest(
                serviceId, null, "AC", start, null, "Address snapshot", "Issue details",
                "STANDARD", null, null, addressId, null, null, "REPAIR", List.of(mediaId)));
        ActorContext owner = new ActorContext("pg-media-owner", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_CUSTOMER), Set.of(), Set.of(), Set.of());
        ActorContext otherOrganization = new ActorContext("pg-other-org", AccessMode.ORGANIZATION,
                UUID.randomUUID(), Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(), Set.of(), Set.of());

        IssueMediaUrlResponse authorized = service.resolveIssueMediaUrl(booking.id(), mediaId, owner);
        assertThat(authorized.url()).contains(mediaId.toString());
        assertThatThrownBy(() -> service.resolveIssueMediaUrl(booking.id(), mediaId, otherOrganization))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> service.resolveIssueMediaUrl(booking.id(), unrelatedMediaId, owner))
                .isInstanceOf(DomainException.class);
        verify(workEvidenceStorage, times(1)).createSignedUrlForMedia(mediaId, null, null, 300);
    }

    private static ResolvedServiceAddress resolvedAddress(UUID id) {
        return new ResolvedServiceAddress(
                id, "PG Customer", "0900000000", "10 Hai Ba Trung", "26734", "Phường Tân Định",
                "79", "Thành phố Hồ Chí Minh", "10 Hai Bà Trưng, Phường Tân Định, Thành phố Hồ Chí Minh",
                10.78, 106.69);
    }
}
