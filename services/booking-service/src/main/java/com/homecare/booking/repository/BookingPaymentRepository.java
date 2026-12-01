package com.homecare.booking.repository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.homecare.booking.entity.BookingPaymentEntity;

public interface BookingPaymentRepository extends JpaRepository<BookingPaymentEntity, UUID> {
    List<BookingPaymentEntity> findByBookingIdIn(Collection<UUID> bookingIds);

    List<BookingPaymentEntity> findByBookingIdOrderByConfirmedAtAscIdAsc(UUID bookingId);
}
