package com.homecare.review.repository;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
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
}
