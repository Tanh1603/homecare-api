package com.homecare.booking.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.homecare.booking.entity.BookingPartsUsageEntity;

public interface BookingPartsUsageRepository extends JpaRepository<BookingPartsUsageEntity, UUID> {

    List<BookingPartsUsageEntity> findByBookingIdOrderByCreatedAtAsc(UUID bookingId);

    Optional<BookingPartsUsageEntity> findByBookingIdAndIdempotencyKey(UUID bookingId, String idempotencyKey);

    boolean existsByClaimOperationId(String claimOperationId);

    boolean existsByPartsRequestId(UUID partsRequestId);
}
