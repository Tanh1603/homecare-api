package com.homecare.review.repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.homecare.review.entity.ReviewRatingAggregateEntity;
import com.homecare.review.entity.ReviewRatingAggregateEntity.AggregateKey;

import jakarta.persistence.LockModeType;

public interface ReviewRatingAggregateRepository extends JpaRepository<ReviewRatingAggregateEntity, AggregateKey> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select a from ReviewRatingAggregateEntity a
            where a.id.targetType = :targetType
              and a.id.targetId = :targetId
            """)
    Optional<ReviewRatingAggregateEntity> findForUpdate(
            @Param("targetType") String targetType,
            @Param("targetId") UUID targetId);

    @Modifying
    @Query(value = """
            INSERT INTO review_rating_aggregates (
                target_type, target_id, revision, rating_avg, review_count, calculated_at
            ) VALUES (
                :targetType, :targetId, 0, 0.0, 0, :calculatedAt
            )
            """, nativeQuery = true)
    int insertIfAbsent(
            @Param("targetType") String targetType,
            @Param("targetId") UUID targetId,
            @Param("calculatedAt") Instant calculatedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE review_rating_aggregates
            SET revision = revision + 1,
                rating_avg = :ratingAvg,
                review_count = :reviewCount,
                calculated_at = :calculatedAt
            WHERE target_type = :targetType
              AND target_id = :targetId
            """, nativeQuery = true)
    int incrementAndUpdate(
            @Param("targetType") String targetType,
            @Param("targetId") UUID targetId,
            @Param("ratingAvg") double ratingAvg,
            @Param("reviewCount") int reviewCount,
            @Param("calculatedAt") Instant calculatedAt);
}
