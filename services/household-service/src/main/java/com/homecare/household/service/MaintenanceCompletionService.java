package com.homecare.household.service;

import java.time.Clock;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.household.client.BookingUsageGrpcClient;
import com.homecare.household.dto.HouseholdDtos.CompleteMaintenanceScheduleRequest;
import com.homecare.household.dto.HouseholdDtos.MaintenanceCompletionResponse;

import lombok.RequiredArgsConstructor;

/** Keeps the remote Booking verification outside the Household transaction and schedule lock. */
@Service
@RequiredArgsConstructor
public class MaintenanceCompletionService {

    private static final Set<String> COMPLETION_MODES = Set.of("SELF_REPORTED", "BOOKING_VERIFIED");

    private final BookingUsageGrpcClient bookingClient;
    private final HouseholdDomainService householdService;
    private final Clock clock;

    public MaintenanceCompletionResponse complete(
            String ownerProfileId,
            UUID scheduleId,
            CompleteMaintenanceScheduleRequest request) {
        String mode = request.mode().trim().toUpperCase(Locale.ROOT);
        if (!COMPLETION_MODES.contains(mode)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Unsupported completion mode.");
        }
        if ("SELF_REPORTED".equals(mode) && !request.confirmed()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Customer confirmation is required for self-reported maintenance.");
        }
        if ("BOOKING_VERIFIED".equals(mode) && request.bookingId() == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "bookingId is required for Booking-verified completion.");
        }

        UUID deviceId = householdService.requireScheduleDeviceForCompletion(ownerProfileId, scheduleId);
        BookingUsageGrpcClient.CareHistoryBooking booking = request.bookingId() == null
                ? null
                : bookingClient.verifyBookingForCareHistory(request.bookingId(), ownerProfileId, deviceId);
        if ("BOOKING_VERIFIED".equals(mode) && (booking == null || !booking.accepted())) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Only an accepted Booking can verify maintenance completion.");
        }
        if ("SELF_REPORTED".equals(mode) && booking != null && booking.accepted()) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "This Booking is accepted. Choose Booking-verified completion instead.");
        }

        try {
            return householdService.completeMaintenanceSchedule(ownerProfileId, scheduleId, request, booking, clock.instant());
        } catch (DataIntegrityViolationException concurrentInsert) {
            // A Booking acceptance event may insert the same booking/kind concurrently. Re-read under the
            // schedule lock so the winning row is associated once or a genuine cross-occurrence conflict is returned.
            return householdService.completeMaintenanceSchedule(ownerProfileId, scheduleId, request, booking, clock.instant());
        }
    }
}
