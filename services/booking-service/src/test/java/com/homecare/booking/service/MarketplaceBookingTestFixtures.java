package com.homecare.booking.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.HouseholdVerificationClient.ResolvedServiceAddress;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.dto.BookingDtos.CreateBookingRequest;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** Shared fixtures for marketplace booking tests that use the saved-address contract. */
final class MarketplaceBookingTestFixtures {
    private MarketplaceBookingTestFixtures() { }

    static void stubSavedAddressAndCoverage(
            HouseholdVerificationClient household,
            ProviderGrpcClientAdapter provider) {
        when(household.resolveUserAddress(any(), anyString())).thenAnswer(invocation -> {
            UUID addressId = invocation.getArgument(0);
            return new ResolvedServiceAddress(addressId, "Customer", "0900000000", "Test address",
                    "26734", "Test ward", "79", "Ho Chi Minh City", "Test address, Ho Chi Minh City", null, null);
        });
        when(provider.verifyOffering(any(UUID.class), anyString(), anyString())).thenAnswer(invocation -> {
            var response = provider.verifyOffering(invocation.getArgument(0));
            return response.toBuilder().setCoverageChecked(true).setCoverageMatched(true).build();
        });
    }

    static CreateBookingRequest request(
            UUID serviceId, UUID deviceId, String deviceType, Instant start,
            Instant end, String address, String notes) {
        return new CreateBookingRequest(serviceId, deviceId, deviceType, start, end, address, notes,
                "STANDARD", null, null, UUID.randomUUID(), null, null, "REPAIR", List.of());
    }

    static CreateBookingRequest withSavedAddress(CreateBookingRequest request) {
        return new CreateBookingRequest(request.serviceId(), request.deviceId(), request.deviceType(),
                request.preferredStart(), request.preferredEnd(), request.address(), request.notes(),
                request.bookingType(), request.warrantyId(), request.preferredProviderId(),
                request.serviceAddressId() == null ? UUID.randomUUID() : request.serviceAddressId(),
                request.orderId(), request.orderLineId(), request.purpose(), request.issueMediaIds());
    }
}
