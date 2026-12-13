package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.ServiceRequestEntity;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.booking.repository.ServiceRequestRepository;

class DiagnosticReleaseTest {
    @Test
    void missingLifecycleCannotClearAssignedDiagnostic() {
        var requests = mock(ServiceRequestRepository.class);
        var bookings = mock(BookingRepository.class);
        var service = new ServiceRequestService(null, requests, null, bookings, null, null, null, null, null, null, null);
        UUID id = UUID.randomUUID();
        var request = ServiceRequestEntity.builder().requesterProfileId("owner")
                .status("DIAGNOSTIC_BOOKED").diagnosticBookingId(id).build();
        var booking = BookingEntity.builder().status("ASSIGNED").purpose("DIAGNOSTIC").build();
        when(requests.lockById(id)).thenReturn(Optional.of(request));
        when(bookings.lockById(id)).thenReturn(Optional.of(booking));
        assertThatThrownBy(() -> service.cancelServiceRequest("owner", id, "cancel"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("allocation release");
        verify(bookings, never()).save(any());
    }
}
