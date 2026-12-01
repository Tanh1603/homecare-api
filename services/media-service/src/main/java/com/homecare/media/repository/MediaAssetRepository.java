package com.homecare.media.repository;

import com.homecare.media.entity.MediaAssetEntity;
import com.homecare.media.entity.MediaAssetEntity.MediaStatus;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface MediaAssetRepository extends JpaRepository<MediaAssetEntity, UUID> {

    List<MediaAssetEntity> findByIdIn(Collection<UUID> ids);

    List<MediaAssetEntity> findByReservationId(UUID reservationId);

    Optional<MediaAssetEntity> findByBucketAndObjectKey(String bucket, String objectKey);

    long countByUploaderUserIdAndStatus(String uploaderUserId, MediaStatus status);

    List<MediaAssetEntity> findByStatusOrderByDeleteAfterAsc(MediaStatus status, Pageable pageable);

    @Query("""
            SELECT m FROM MediaAssetEntity m
            WHERE m.ownerService = :ownerService
              AND m.status = :status
            ORDER BY m.reservationExpiresAt ASC
            """)
    List<MediaAssetEntity> findByOwnerServiceAndStatusOrderByReservationExpiresAtAsc(
            @Param("ownerService") String ownerService,
            @Param("status") MediaStatus status,
            Pageable pageable);

    @Query("""
            SELECT COUNT(m) FROM MediaAssetEntity m
            WHERE m.status = :status AND m.expiresAt < :now
            """)
    long countExpiredByStatus(@Param("status") MediaStatus status, @Param("now") Instant now);

    long countByStatus(MediaStatus status);

    @Query("""
            SELECT COUNT(m) FROM MediaAssetEntity m
            WHERE m.status IN :statuses AND (m.deleteAfter IS NULL OR m.deleteAfter <= :now)
            """)
    long countEligibleForDeleteQueue(@Param("statuses") Collection<MediaStatus> statuses, @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE MediaAssetEntity m
            SET m.status = com.homecare.media.entity.MediaAssetEntity$MediaStatus.EXPIRED,
                m.deleteAfter = m.uploadUrlExpiresAt,
                m.updatedAt = :now
            WHERE m.status = com.homecare.media.entity.MediaAssetEntity$MediaStatus.PENDING
              AND m.expiresAt < :now
            """)
    int markExpiredPending(@Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE MediaAssetEntity m
            SET m.status = com.homecare.media.entity.MediaAssetEntity$MediaStatus.EXPIRED,
                m.deleteAfter = null,
                m.updatedAt = :now
            WHERE m.status = com.homecare.media.entity.MediaAssetEntity$MediaStatus.VERIFIED
              AND m.expiresAt < :now
            """)
    int markExpiredUnattachedVerified(@Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE MediaAssetEntity m
            SET m.status = com.homecare.media.entity.MediaAssetEntity$MediaStatus.RECONCILIATION_REQUIRED,
                m.updatedAt = :now
            WHERE m.status = com.homecare.media.entity.MediaAssetEntity$MediaStatus.RESERVED
              AND m.reservationExpiresAt IS NOT NULL
              AND m.reservationExpiresAt < :now
            """)
    int markStaleReservationsForReconciliation(@Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE MediaAssetEntity m
            SET m.status = com.homecare.media.entity.MediaAssetEntity$MediaStatus.DELETE_PENDING,
                m.updatedAt = :now
            WHERE m.status IN :eligibleStatuses
              AND (m.deleteAfter IS NULL OR m.deleteAfter <= :now)
            """)
    int enqueueEligibleForDeletion(
            @Param("eligibleStatuses") Collection<MediaStatus> eligibleStatuses,
            @Param("now") Instant now);
}
