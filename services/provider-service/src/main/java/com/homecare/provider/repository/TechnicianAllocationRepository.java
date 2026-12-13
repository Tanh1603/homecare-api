package com.homecare.provider.repository;

import com.homecare.provider.entity.TechnicianAllocation;

import static jakarta.persistence.LockModeType.PESSIMISTIC_WRITE;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TechnicianAllocationRepository extends JpaRepository<TechnicianAllocation, UUID> {
    @Query("select coalesce(max(a.generation), 0) from TechnicianAllocation a where a.bookingId = :bookingId")
    long maxGenerationForBooking(@Param("bookingId") UUID bookingId);
    Optional<TechnicianAllocation> findByIntentId(String intentId);
    @Lock(PESSIMISTIC_WRITE)
    @Query("select a from TechnicianAllocation a where a.operationId = :operationId and a.status = 'ALLOCATED'")
    Optional<TechnicianAllocation> lockByOperationId(UUID operationId);

    @Lock(PESSIMISTIC_WRITE)
    @Query("select a from TechnicianAllocation a where a.bookingId = :bookingId and a.status = 'ALLOCATED'")
    Optional<TechnicianAllocation> lockByBookingId(UUID bookingId);

    @Lock(PESSIMISTIC_WRITE)
    @Query("""
            select a from TechnicianAllocation a
            where a.bookingId = :bookingId
              and a.status = 'ALLOCATED'
              and a.generation = :expectedGeneration
            """)
    Optional<TechnicianAllocation> lockByBookingIdAndGeneration(
            @Param("bookingId") UUID bookingId,
            @Param("expectedGeneration") long expectedGeneration);

    Optional<TechnicianAllocation> findByBookingIdAndStatus(UUID bookingId, String status);

    List<TechnicianAllocation> findByBookingIdInAndStatus(List<UUID> bookingIds, String status);
    List<TechnicianAllocation> findByTechnicianIdAndStatus(UUID technicianId, String status);

    @Query(value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(:lockKey)) t", nativeQuery = true)
    Integer acquireAdvisoryXactLock(@Param("lockKey") long lockKey);

    @Query("""
            select a from TechnicianAllocation a
            where a.technicianId = :techId
              and a.status = 'ALLOCATED'
              and a.startsAt < :reqEnd
              and a.endsAt > :reqStart
            """)
    List<TechnicianAllocation> findActiveOverlapping(
            @Param("techId") UUID techId,
            @Param("reqStart") Instant reqStart,
            @Param("reqEnd") Instant reqEnd);

    @Query("""
            select a from TechnicianAllocation a
            where a.technicianId = :techId
              and a.status = 'ALLOCATED'
              and coalesce(a.effectiveStartsAt, a.startsAt) < :reqEffectiveEnd
              and coalesce(a.effectiveEndsAt, a.endsAt) > :reqEffectiveStart
            """)
    List<TechnicianAllocation> findActiveOverlappingBuffered(
            @Param("techId") UUID techId,
            @Param("reqEffectiveStart") Instant reqEffectiveStart,
            @Param("reqEffectiveEnd") Instant reqEffectiveEnd);

    @Query("""
            select a from TechnicianAllocation a
            where a.providerId = :providerId
              and a.status = 'ALLOCATED'
              and coalesce(a.effectiveStartsAt, a.startsAt) < :rangeEnd
              and coalesce(a.effectiveEndsAt, a.endsAt) > :rangeStart
            order by a.startsAt asc, a.id asc
            """)
    List<TechnicianAllocation> findActiveByProviderOverlapping(
            @Param("providerId") UUID providerId,
            @Param("rangeStart") Instant rangeStart,
            @Param("rangeEnd") Instant rangeEnd);
}
