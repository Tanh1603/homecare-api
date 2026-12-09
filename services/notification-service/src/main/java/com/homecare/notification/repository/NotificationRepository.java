package com.homecare.notification.repository;

import com.homecare.notification.entity.NotificationEntity;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface NotificationRepository extends JpaRepository<NotificationEntity, UUID> {
    long countByRecipientIdAndReadFalseAndDeletedAtIsNull(String recipientId);
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update NotificationEntity n set n.read = true, n.readAt = :now where n.recipientId = :recipientId and n.read = false and n.deletedAt is null")
    int markAllRead(String recipientId, Instant now);
    Optional<NotificationEntity> findByDedupeKey(String dedupeKey);
    Optional<NotificationEntity> findByIdAndDeletedAtIsNull(UUID id);
    Page<NotificationEntity> findByRecipientIdAndDeletedAtIsNullOrderByCreatedAtDesc(String recipientId, Pageable pageable);
}
