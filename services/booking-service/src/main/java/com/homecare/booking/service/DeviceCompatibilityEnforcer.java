package com.homecare.booking.service;

import java.util.Locale;
import java.util.UUID;

import org.springframework.http.HttpStatus;

import com.homecare.booking.client.HouseholdVerificationClient.VerifiedDeviceDetails;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.client.ProviderGrpcClientAdapter.CompatibilityCheckResult;
import com.homecare.booking.exception.BookingErrorCode;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * Authoritative device compatibility guard shared by Booking and ServiceRequest creation flows.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
final class DeviceCompatibilityEnforcer {

    static void enforce(
            ProviderGrpcClientAdapter providerGrpcClient,
            String compatibilityMode,
            UUID serviceOfferingId,
            VerifiedDeviceDetails verifiedDevice,
            boolean isWarrantyClaim,
            boolean allowUnknownForQuoteOrDiagnostic) {
        if (isWarrantyClaim || serviceOfferingId == null) {
            return;
        }
        if (!"RESTRICTED".equalsIgnoreCase(compatibilityMode)
                && !"ALL_OF_SUPPORTED_TYPES".equalsIgnoreCase(compatibilityMode)) {
            return;
        }

        // Authoritative Household specs only; never trust client-supplied deviceType or category fallback.
        String deviceType = "";
        String brand = "";
        String model = "";
        String specsJson = "";

        if (verifiedDevice != null) {
            if (verifiedDevice.deviceType() != null && !verifiedDevice.deviceType().isBlank()) {
                deviceType = verifiedDevice.deviceType();
            }
            brand = verifiedDevice.brand() != null ? verifiedDevice.brand() : "";
            model = verifiedDevice.model() != null ? verifiedDevice.model() : "";
            specsJson = verifiedDevice.specsJson() != null ? verifiedDevice.specsJson() : "";
        }

        CompatibilityCheckResult result;
        try {
            result = providerGrpcClient.checkDeviceCompatibility(
                    serviceOfferingId, deviceType, brand, model, specsJson);
        } catch (DomainException ex) {
            throw ex;
        } catch (StatusRuntimeException ex) {
            if (ex.getStatus().getCode() == Status.Code.INVALID_ARGUMENT) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        ex.getStatus().getDescription() != null
                                ? ex.getStatus().getDescription()
                                : "Invalid device compatibility request.");
            }
            throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE,
                    "Unable to verify device compatibility.");
        } catch (Exception ex) {
            throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE,
                    "Unable to verify device compatibility.");
        }

        if (result == null || result.status() == null) {
            throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE,
                    "Unable to verify device compatibility.");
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
            case "UNKNOWN" -> {
                if (allowUnknownForQuoteOrDiagnostic) {
                    return;
                }
                String reason = result.reasons() != null && !result.reasons().isEmpty()
                        ? String.join("; ", result.reasons())
                        : "Device specifications are insufficient to verify compatibility.";
                throw new DomainException(HttpStatus.CONFLICT, "DEVICE_COMPATIBILITY_UNKNOWN", reason);
            }
            default -> throw new DomainException(BookingErrorCode.SERVICE_NOT_AVAILABLE,
                    "Unable to verify device compatibility.");
        }
    }
}
