package com.homecare.booking.service;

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
import io.grpc.StatusRuntimeException;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Non-mutating availability preview coordinator (MVP-05.1).
 * Authorizes customer saved address and household device through HouseholdVerificationClient,
 * then queries provider-service in a single read-only gRPC call without reserving any slot or technician.
 */
@Service
@RequiredArgsConstructor
public class BookingAvailabilityPreviewService {

    private static final Logger log = LoggerFactory.getLogger(BookingAvailabilityPreviewService.class);

    private final HouseholdVerificationClient householdClient;
    private final ProviderGrpcClientAdapter providerGrpcClient;

    @Transactional(readOnly = true)
    public AvailabilityPreviewResponse preview(String requesterProfileId, AvailabilityPreviewRequest request) {
        if (request.serviceAddressId() == null) {
            return missingAddress();
        }

        String provinceCode;
        String wardCode;
        try {
            ResolvedServiceAddress resolved = householdClient.resolveUserAddress(
                    request.serviceAddressId(), requesterProfileId);
            provinceCode = resolved.provinceCode();
            wardCode = resolved.wardCode();
        } catch (DomainException ex) {
            if (BookingErrorCode.HOUSEHOLD_SERVICE_UNAVAILABLE.name().equals(ex.errorCode())) {
                return dependencyUnavailable("Không thể xác minh địa chỉ dịch vụ lúc này. Vui lòng thử lại.");
            }
            throw ex;
        }
        if (provinceCode == null || provinceCode.isBlank() || wardCode == null || wardCode.isBlank()) {
            return missingAddress();
        }

        // Never trust client-supplied deviceType/attributes; resolve exclusively from Household when deviceId is provided.
        String deviceType = "";
        String brand = "";
        String model = "";
        String specsJson = "";
        boolean hasDevice = false;
        if (request.deviceId() != null) {
            try {
                VerifiedDeviceDetails details = householdClient.verifyDeviceDetails(
                        request.deviceId(), requesterProfileId);
                if (details != null) {
                    hasDevice = true;
                    if (details.deviceType() != null && !details.deviceType().isBlank()) {
                        deviceType = details.deviceType();
                    }
                    brand = details.brand() != null ? details.brand() : "";
                    model = details.model() != null ? details.model() : "";
                    specsJson = details.specsJson() != null ? details.specsJson() : "";
                }
            } catch (DomainException ex) {
                if (BookingErrorCode.HOUSEHOLD_SERVICE_UNAVAILABLE.name().equals(ex.errorCode())) {
                    return dependencyUnavailable("Không thể xác minh thiết bị gia đình lúc này. Vui lòng thử lại.");
                }
                throw ex;
            }
        }

        try {
            AvailabilityPreviewResult result = providerGrpcClient.previewOfferingAvailability(
                    request.serviceId(),
                    provinceCode,
                    wardCode,
                    request.preferredStart(),
                    request.preferredEnd(),
                    deviceType,
                    brand,
                    model,
                    specsJson,
                    hasDevice);
            return new AvailabilityPreviewResponse(
                    result.status(),
                    result.reasonCodes(),
                    result.messages(),
                    result.missingSpecKeys(),
                    result.estimatedDurationMinutes(),
                    result.priceType(),
                    result.basePrice(),
                    result.inspectionFee(),
                    result.inspectionFeePolicy(),
                    result.compatibilityStatus(),
                    result.compatibilityMode(),
                    result.feasibleViaReplan(),
                    result.outcomeStatus(),
                    result.bufferPrepMinutes(),
                    result.bufferTravelMinutes(),
                    result.bufferCleanupMinutes());
        } catch (DomainException ex) {
            throw ex;
        } catch (StatusRuntimeException ex) {
            if (ex.getStatus().getCode() == Status.Code.INVALID_ARGUMENT) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        ex.getStatus().getDescription() != null
                                ? ex.getStatus().getDescription()
                                : "Yêu cầu kiểm tra lịch trống không hợp lệ.");
            }
            log.warn("Provider availability preview gRPC failure ({}: {})",
                    ex.getStatus().getCode(), ex.getMessage());
            return dependencyUnavailable("Dịch vụ kiểm tra lịch trống tạm thời gián đoạn. Vui lòng thử lại.");
        } catch (Exception ex) {
            log.warn("Provider availability preview unexpected error: {}", ex.getMessage());
            return dependencyUnavailable("Dịch vụ kiểm tra lịch trống tạm thời gián đoạn. Vui lòng thử lại.");
        }
    }

    private static AvailabilityPreviewResponse dependencyUnavailable(String message) {
        return defaultResponse("DEPENDENCY_UNAVAILABLE", "DEPENDENCY_UNAVAILABLE", message);
    }

    private static AvailabilityPreviewResponse missingAddress() {
        return defaultResponse(
                "MISSING_REQUIRED_INFO",
                "MISSING_ADDRESS",
                "Vui lòng chọn địa chỉ dịch vụ có đầy đủ mã tỉnh/thành và phường/xã.");
    }

    private static AvailabilityPreviewResponse defaultResponse(String status, String reasonCode, String message) {
        return new AvailabilityPreviewResponse(
                status,
                List.of(reasonCode),
                List.of(message),
                List.of(),
                60,
                "FIXED",
                0L,
                0L,
                "NO_FEE",
                "UNKNOWN",
                "NOT_APPLICABLE");
    }
}
