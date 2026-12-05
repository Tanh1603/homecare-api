package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.HouseholdVerificationClient.ResolvedServiceAddress;
import com.homecare.booking.client.HouseholdVerificationClient.VerifiedDeviceDetails;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.client.ProviderGrpcClientAdapter.AvailabilityPreviewResult;
import com.homecare.booking.dto.BookingDtos.AvailabilityPreviewRequest;
import com.homecare.booking.dto.BookingDtos.AvailabilityPreviewResponse;
import com.homecare.booking.exception.BookingErrorCode;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import io.grpc.Status;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BookingAvailabilityAndIntakeTest {

    private HouseholdVerificationClient householdClient;
    private ProviderGrpcClientAdapter providerGrpcClient;
    private BookingAvailabilityPreviewService previewService;

    @BeforeEach
    void setUp() {
        householdClient = mock(HouseholdVerificationClient.class);
        providerGrpcClient = mock(ProviderGrpcClientAdapter.class);
        previewService = new BookingAvailabilityPreviewService(householdClient, providerGrpcClient);
    }

    @Test
    void previewResolvesAuthorizedAddressAndDeviceAndReturnsAvailable() {
        UUID serviceId = UUID.randomUUID();
        UUID addressId = UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();
        Instant start = Instant.now().plus(3, ChronoUnit.HOURS);

        when(householdClient.resolveUserAddress(addressId, "cust-1"))
                .thenReturn(new ResolvedServiceAddress(
                        addressId, "Nguyễn An", "0909123456", "123 Lê Lợi",
                        "26734", "Phường Bến Nghé", "79", "TP. Hồ Chí Minh",
                        "123 Lê Lợi, Phường Bến Nghé, TP. Hồ Chí Minh", 10.77, 106.70));
        when(householdClient.verifyDeviceDetails(deviceId, "cust-1"))
                .thenReturn(new VerifiedDeviceDetails(
                        deviceId, "AIR_CONDITIONER", "Daikin", "FTC35", "{\"cooling_capacity_btu\":12000}"));
        when(providerGrpcClient.previewOfferingAvailability(
                eq(serviceId), eq("79"), eq("26734"), eq(start), eq(null),
                eq("AIR_CONDITIONER"), eq("Daikin"), eq("FTC35"),
                eq("{\"cooling_capacity_btu\":12000}"), eq(true)))
                .thenReturn(new AvailabilityPreviewResult(
                        "AVAILABLE", List.of(), List.of(), List.of(),
                        60, "FIXED", 250_000L, 0L, "NO_FEE", "COMPATIBLE", "RESTRICTED"));

        AvailabilityPreviewResponse response = previewService.preview(
                "cust-1",
                new AvailabilityPreviewRequest(serviceId, addressId, deviceId, null, start, null));

        assertThat(response.status()).isEqualTo("AVAILABLE");
        assertThat(response.basePrice()).isEqualTo(250_000L);
        assertThat(response.compatibilityStatus()).isEqualTo("COMPATIBLE");
        verify(householdClient).resolveUserAddress(addressId, "cust-1");
        verify(householdClient).verifyDeviceDetails(deviceId, "cust-1");
    }

    @Test
    void previewPropagatesUnauthorizedAddressWithoutCallingProvider() {
        UUID serviceId = UUID.randomUUID();
        UUID otherAddressId = UUID.randomUUID();
        when(householdClient.resolveUserAddress(otherAddressId, "cust-1"))
                .thenThrow(new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "Address does not belong to user."));

        assertThatThrownBy(() -> previewService.preview(
                "cust-1",
                new AvailabilityPreviewRequest(serviceId, otherAddressId, null, null, Instant.now().plus(2, ChronoUnit.HOURS), null)))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo(CommonErrorCode.RESOURCE_FORBIDDEN.name()));

        verifyNoInteractions(providerGrpcClient);
    }

    @Test
    void previewRequiresAddressAndIgnoresClientSuppliedDeviceTypeWithoutDeviceId() {
        UUID serviceId = UUID.randomUUID();
        UUID addressId = UUID.randomUUID();
        Instant start = Instant.now().plus(3, ChronoUnit.HOURS);

        // Missing serviceAddressId -> MISSING_REQUIRED_INFO without calling provider
        AvailabilityPreviewResponse missingAddr = previewService.preview(
                "cust-1", new AvailabilityPreviewRequest(serviceId, null, null, "AIR_CONDITIONER", start, null));
        assertThat(missingAddr.status()).isEqualTo("MISSING_REQUIRED_INFO");
        assertThat(missingAddr.reasonCodes()).containsExactly("MISSING_ADDRESS");
        verifyNoInteractions(providerGrpcClient);

        // With authorized address but no deviceId, client-supplied deviceType is NOT forwarded
        when(householdClient.resolveUserAddress(addressId, "cust-1"))
                .thenReturn(new ResolvedServiceAddress(
                        addressId, "Nguyễn An", "0909123456", "123 Lê Lợi",
                        "26734", "Phường Bến Nghé", "79", "TP. Hồ Chí Minh",
                        "123 Lê Lợi, Phường Bến Nghé, TP. Hồ Chí Minh", 10.77, 106.70));
        when(providerGrpcClient.previewOfferingAvailability(
                eq(serviceId), eq("79"), eq("26734"), eq(start), eq(null),
                eq(""), eq(""), eq(""), eq(""), eq(false)))
                .thenReturn(new AvailabilityPreviewResult(
                        "MISSING_REQUIRED_INFO", List.of("MISSING_DEVICE_ATTRIBUTES"),
                        List.of("Vui lòng chọn thiết bị gia đình."), List.of(),
                        60, "FIXED", 250_000L, 0L, "NO_FEE", "UNKNOWN", "RESTRICTED"));

        AvailabilityPreviewResponse noDevice = previewService.preview(
                "cust-1", new AvailabilityPreviewRequest(serviceId, addressId, null, "AIR_CONDITIONER", start, null));
        assertThat(noDevice.status()).isEqualTo("MISSING_REQUIRED_INFO");
        verify(providerGrpcClient).previewOfferingAvailability(
                eq(serviceId), eq("79"), eq("26734"), eq(start), eq(null),
                eq(""), eq(""), eq(""), eq(""), eq(false));
    }

    @Test
    void previewFailsClosedWhenSavedAddressHasNoCanonicalLocationCodes() {
        UUID serviceId = UUID.randomUUID();
        UUID addressId = UUID.randomUUID();
        when(householdClient.resolveUserAddress(addressId, "cust-1"))
                .thenReturn(new ResolvedServiceAddress(
                        addressId, "Nguyễn An", "0909123456", "123 Lê Lợi",
                        "", "Phường Bến Nghé", "", "TP. Hồ Chí Minh",
                        "123 Lê Lợi, Phường Bến Nghé, TP. Hồ Chí Minh", 10.77, 106.70));

        AvailabilityPreviewResponse response = previewService.preview(
                "cust-1", new AvailabilityPreviewRequest(
                        serviceId, addressId, null, null, Instant.now().plus(3, ChronoUnit.HOURS), null));

        assertThat(response.status()).isEqualTo("MISSING_REQUIRED_INFO");
        assertThat(response.reasonCodes()).containsExactly("MISSING_ADDRESS");
        verifyNoInteractions(providerGrpcClient);
    }

    @Test
    void previewMapsTransientProviderOrHouseholdFailureToDependencyUnavailable() {
        UUID serviceId = UUID.randomUUID();
        UUID addressId = UUID.randomUUID();
        Instant start = Instant.now().plus(3, ChronoUnit.HOURS);

        when(householdClient.resolveUserAddress(addressId, "cust-1"))
                .thenReturn(new ResolvedServiceAddress(
                        addressId, "Nguyễn An", "0909123456", "123 Lê Lợi",
                        "26734", "Phường Bến Nghé", "79", "TP. Hồ Chí Minh",
                        "123 Lê Lợi, Phường Bến Nghé, TP. Hồ Chí Minh", 10.77, 106.70));
        when(providerGrpcClient.previewOfferingAvailability(
                eq(serviceId), any(), any(), eq(start), any(), anyString(), anyString(), anyString(), anyString(), anyBoolean()))
                .thenThrow(Status.UNAVAILABLE.withDescription("provider down").asRuntimeException());

        AvailabilityPreviewResponse providerDown = previewService.preview(
                "cust-1", new AvailabilityPreviewRequest(serviceId, addressId, null, null, start, null));
        assertThat(providerDown.status()).isEqualTo("DEPENDENCY_UNAVAILABLE");
        assertThat(providerDown.reasonCodes()).containsExactly("DEPENDENCY_UNAVAILABLE");

        UUID deviceId = UUID.randomUUID();
        when(householdClient.verifyDeviceDetails(deviceId, "cust-1"))
                .thenThrow(new DomainException(BookingErrorCode.HOUSEHOLD_SERVICE_UNAVAILABLE));

        AvailabilityPreviewResponse householdDown = previewService.preview(
                "cust-1", new AvailabilityPreviewRequest(serviceId, addressId, deviceId, null, start, null));
        assertThat(householdDown.status()).isEqualTo("DEPENDENCY_UNAVAILABLE");
    }

    @Test
    void normalizeIssueMediaIdsDeduplicatesAndRejectsMoreThanFive() {
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        assertThat(BookingLifecycleService.normalizeIssueMediaIds(List.of(id1, id1, id2)))
                .containsExactly(id1, id2);

        List<UUID> six = List.of(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        assertThatThrownBy(() -> BookingLifecycleService.normalizeIssueMediaIds(six))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode())
                        .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name()));
    }
}
