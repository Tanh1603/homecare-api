package com.homecare.household.client;

import java.util.UUID;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.homecare.booking.v1.BookingVerificationServiceGrpc;
import com.homecare.booking.v1.HasDeviceBookingsRequest;
import com.homecare.booking.v1.HasDeviceBookingsResponse;
import com.homecare.booking.v1.VerifyBookingForCareHistoryRequest;
import com.homecare.booking.v1.VerifyBookingForCareHistoryResponse;
import com.homecare.common.config.HomecareSecurityProperties;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.grpc.interceptor.WorkloadAuthClientInterceptor;

import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import net.devh.boot.grpc.client.inject.GrpcClient;

/**
 * Fail-closed gRPC client to check whether a Device has any linked Booking in booking-service
 * before allowing hard-delete (D-28). If booking-service is unavailable, returns true so the
 * device is safely soft-archived instead of hard-deleted.
 */
@Component
public class BookingUsageGrpcClient {

    public record CareHistoryBooking(
            String status,
            Instant acceptedAt,
            String bookingType,
            String serviceName,
            String providerName,
            String serviceCategoryCode,
            String serviceCategoryName) {
        public boolean accepted() {
            return "ACCEPTED".equalsIgnoreCase(status);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(BookingUsageGrpcClient.class);
    private static final Metadata.Key<String> WORKLOAD_TOKEN_KEY =
            WorkloadAuthClientInterceptor.WORKLOAD_TOKEN_KEY;

    @GrpcClient("bookingService")
    private BookingVerificationServiceGrpc.BookingVerificationServiceBlockingStub bookingStub;

    private final String workloadToken;

    public BookingUsageGrpcClient(HomecareSecurityProperties securityProperties) {
        this.workloadToken = securityProperties.getInternal().getWorkloadToken();
    }

    public boolean hasLinkedBookings(UUID deviceId) {
        if (deviceId == null) {
            return true;
        }
        if (bookingStub == null) {
            log.warn("Booking gRPC stub not initialized for device {}; failing closed -> archive", deviceId);
            return true;
        }
        try {
            Metadata metadata = new Metadata();
            metadata.put(WORKLOAD_TOKEN_KEY, workloadToken);
            HasDeviceBookingsResponse response = bookingStub
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
                    .withDeadlineAfter(3, TimeUnit.SECONDS)
                    .hasDeviceBookings(HasDeviceBookingsRequest.newBuilder()
                            .setDeviceId(deviceId.toString())
                            .build());
            return response.getHasLinkedBookings();
        } catch (Exception e) {
            log.warn("Booking usage gRPC lookup failed for device {} ({}); failing closed -> archive",
                    deviceId, e.getMessage());
            return true;
        }
    }

    public CareHistoryBooking verifyBookingForCareHistory(
            UUID bookingId, String requesterProfileId, UUID deviceId) {
        if (bookingId == null || requesterProfileId == null || requesterProfileId.isBlank() || deviceId == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Booking, Customer, and Device are required for care history verification.");
        }
        if (bookingStub == null) {
            throw new DomainException(CommonErrorCode.MEMBERSHIP_UNAVAILABLE,
                    "Booking verification service is unavailable.");
        }
        try {
            Metadata metadata = new Metadata();
            metadata.put(WORKLOAD_TOKEN_KEY, workloadToken);
            VerifyBookingForCareHistoryResponse response = bookingStub
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
                    .withDeadlineAfter(3, TimeUnit.SECONDS)
                    .verifyBookingForCareHistory(VerifyBookingForCareHistoryRequest.newBuilder()
                            .setBookingId(bookingId.toString())
                            .setRequesterProfileId(requesterProfileId)
                            .setDeviceId(deviceId.toString())
                            .build());
            if (!response.getValid()) {
                throw new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND,
                        "Booking is not available for this device.");
            }
            return new CareHistoryBooking(
                    response.getStatus(),
                    response.getAcceptedAt().isBlank() ? null : Instant.parse(response.getAcceptedAt()),
                    response.getBookingType(),
                    response.getServiceName(),
                    response.getProviderName(),
                    response.getServiceCategoryCode(),
                    response.getServiceCategoryName());
        } catch (StatusRuntimeException ex) {
            log.warn("Booking care-history verification failed for booking {}: status={}",
                    bookingId, ex.getStatus().getCode());
            throw switch (ex.getStatus().getCode()) {
                case NOT_FOUND -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND,
                        "Booking is not available for this device.");
                case INVALID_ARGUMENT -> new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Invalid Booking verification request.");
                default -> new DomainException(CommonErrorCode.MEMBERSHIP_UNAVAILABLE,
                        "Booking verification service is unavailable.");
            };
        } catch (DomainException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("Booking care-history verification response invalid for booking {}", bookingId);
            throw new DomainException(CommonErrorCode.MEMBERSHIP_UNAVAILABLE,
                    "Booking verification service returned an invalid response.");
        }
    }
}
