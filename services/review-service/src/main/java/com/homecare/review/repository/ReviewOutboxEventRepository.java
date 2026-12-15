package com.homecare.review.repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.homecare.review.entity.ReviewOutboxEventEntity;

public interface ReviewOutboxEventRepository extends JpaRepository<ReviewOutboxEventEntity, UUID> {

    @Query(value = """
            SELECT * FROM review_outbox_events
            WHERE status = 'PENDING'
              AND (next_attempt_at IS NULL OR next_attempt_at <= :now)
            ORDER BY created_at ASC
            LIMIT 50
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<ReviewOutboxEventEntity> findPendingDueEvents(@Param("now") Instant now);

    long countByStatus(String status);
}
