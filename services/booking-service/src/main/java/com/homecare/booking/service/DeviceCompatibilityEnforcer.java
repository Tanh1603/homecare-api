package com.homecare.booking.service;

import java.util.Locale;
import java.util.UUID;

import org.springframework.http.HttpStatus;

import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.HouseholdVerificationClient.VerifiedDeviceDetails;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.client.ProviderGrpcClientAdapter.CompatibilityCheckResult;
import com.homecare.booking.exception.BookingErrorCode;
import com.homecare.common.error.DomainException;

/**
 * Authoritative device compatibility guard shared by Booking and ServiceRequest creation flows.
 */
final class DeviceCompatibilityEnforcer {

    private DeviceCompatibilityEnforcer() {
    }

    static void enforce(
            ProviderGrpcClientAdapter providerGrpcClient,
            HouseholdVerificationClient householdClient,
            String compatibilityMode,
            UUID serviceOfferingId,
            UUID deviceId,
            String requesterProfileId,
            String fallbackDeviceType,
            boolean isWarrantyClaim,
            boolean allowUnknownForQuoteOrDiagnostic) {
        if (isWarrantyClaim || serviceOfferingId == null || providerGrpcClient == null) {
            return;
        }
        if (!"RESTRICTED".equalsIgnoreCase(compatibilityMode)
                && !"ALL_OF_SUPPORTED_TYPES".equalsIgnoreCase(compatibilityMode)) {
            return;
        }

        String deviceType = fallbackDeviceType != null ? fallbackDeviceType : "";
        String brand = "";
        String model = "";
        String specsJson = "";

        if (deviceId != null && householdClient != null) {
            VerifiedDeviceDetails details = householdClient.verifyDeviceDetails(deviceId, requesterProfileId);
            if (details != null) {
                if (details.deviceType() != null && !details.deviceType().isBlank()) {
                    deviceType = details.deviceType();
                }
                brand = details.brand() != null ? details.brand() : "";
                model = details.model() != null ? details.model() : "";
                specsJson = details.specsJson() != null ? details.specsJson() : "";
            } else {
                String resolved = householdClient.verifyDeviceOrFallback(deviceId, requesterProfileId, deviceType);
                if (resolved != null && !resolved.isBlank()) {
                    deviceType = resolved;
                }
            }
        }

        CompatibilityCheckResult result;
        try {
            result = providerGrpcClient.checkDeviceCompatibility(
                    serviceOfferingId, deviceType, brand, model, specsJson);
        } catch (DomainException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE,
                    "Unable to verify device compatibility.");
        }

        if (result == null || result.status() == null) {
            if (allowUnknownForQuoteOrDiagnostic) {
                return;
            }
            throw new DomainException(HttpStatus.CONFLICT, "DEVICE_COMPATIBILITY_UNKNOWN",
                    "Device compatibility could not be verified.");
        }

        String normalizedStatus = result.status().trim().toUpperCase(Locale.ROOT);
        switch (normalizedStatus) {
            case "COMPATIBLE" -> {
            }
            case "INCOMPATIBLE" -> {
                String reason = result.reasons() != null && !result.reasons().isEmpty()
                        ? String.join("; ", result.reasons())
                        : "Device is not compatible with this service offering.";
                throw new DomainException(HttpStatus.CONFLICT, "DEVICE_INCOMPATIBLE", reason);
            }
            default -> {
                if (allowUnknownForQuoteOrDiagnostic) {
                    return;
                }
                String reason = result.reasons() != null && !result.reasons().isEmpty()
                        ? String.join("; ", result.reasons())
                        : "Device specifications are insufficient to verify compatibility.";
                throw new DomainException(HttpStatus.CONFLICT, "DEVICE_COMPATIBILITY_UNKNOWN", reason);
            }
        }
    }
}
