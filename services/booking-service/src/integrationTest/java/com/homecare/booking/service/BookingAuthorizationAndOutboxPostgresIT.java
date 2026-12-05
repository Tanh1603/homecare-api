package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.HouseholdVerificationClient.ResolvedServiceAddress;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.dto.BookingDtos.CreateBookingRequest;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.provider.v1.VerifyOfferingResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest
@Testcontainers
@TestPropertySource(properties = {
        "spring.task.scheduling.enabled=false",
        "spring.rabbitmq.listener.simple.auto-startup=false"
})
class BookingAuthorizationAndOutboxPostgresIT {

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

    @Test
    void enforcesPaginationIsolationAndSkipLockedOutboxOnPostgres() {
        UUID serviceId = UUID.randomUUID();
        when(householdVerificationClient.verifyDeviceOrFallback(any(), anyString(), anyString())).thenReturn("AC");
        when(providerGrpcClient.verifyOffering(serviceId)).thenReturn(VerifyOfferingResponse.newBuilder()
                .setServiceId(serviceId.toString()).setName("AC Clean").setBasePrice(300_000L)
                .setActive(true).setCategory("AC").setEstimatedDurationMinutes(60).build());
        when(providerGrpcClient.verifyOffering(eq(serviceId), anyString(), anyString()))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString()).setName("AC Clean").setBasePrice(300_000L)
                        .setActive(true).setCategory("AC").setEstimatedDurationMinutes(60)
                        .setCoverageChecked(true).setCoverageMatched(true).build());
        when(providerGrpcClient.allocateTechnician(any(), anyString(), any(), any(), anyString(), any(), any(), any(), anyBoolean()))
                .thenReturn(AllocateTechnicianResponse.newBuilder().setAllocated(false).setFailureReason("BUSY").build());

        UUID addressA = UUID.randomUUID();
        UUID addressB = UUID.randomUUID();
        when(householdVerificationClient.resolveUserAddress(addressA, "pg-buyer-a"))
                .thenReturn(resolvedAddress(addressA));
        when(householdVerificationClient.resolveUserAddress(addressB, "pg-buyer-b"))
                .thenReturn(resolvedAddress(addressB));
        service.createBooking("pg-buyer-a", new CreateBookingRequest(
                serviceId, null, "AC", Instant.now().plus(2, ChronoUnit.HOURS), null, "Addr A", null,
                "STANDARD", null, null, addressA));
        service.createBooking("pg-buyer-b", new CreateBookingRequest(
                serviceId, null, "AC", Instant.now().plus(3, ChronoUnit.HOURS), null, "Addr B", null,
                "STANDARD", null, null, addressB));

        ActorContext buyerA = new ActorContext("pg-buyer-a", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_CUSTOMER), Set.of(), Set.of(), Set.of());
        var page = service.listBookingsPage(buyerA, 1, 20, null, null);
        assertThat(page.items()).hasSize(1);
        assertThat(page.pagination().totalItems()).isEqualTo(1);
        assertThat(outboxRepository.findPendingDueEvents(Instant.now().plusSeconds(60))).isNotEmpty();
    }

    private static ResolvedServiceAddress resolvedAddress(UUID id) {
        return new ResolvedServiceAddress(
                id, "PG Customer", "0900000000", "10 Hai Ba Trung", "26734", "Phường Tân Định",
                "79", "Thành phố Hồ Chí Minh", "10 Hai Bà Trưng, Phường Tân Định, Thành phố Hồ Chí Minh",
                10.78, 106.69);
    }
}
