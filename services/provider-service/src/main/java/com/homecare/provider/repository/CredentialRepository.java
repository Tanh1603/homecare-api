package com.homecare.provider.repository;

import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialTargetScope;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CredentialRepository extends JpaRepository<CredentialEntity, UUID> {

    List<CredentialEntity> findByOwnerTypeAndOwnerIdOrderByUpdatedAtDescCreatedAtDesc(
            CredentialTargetScope ownerType, UUID ownerId);

    List<CredentialEntity> findByOwnerTypeAndOwnerIdInOrderByUpdatedAtDescCreatedAtDesc(
            CredentialTargetScope ownerType, Collection<UUID> ownerIds);

    Optional<CredentialEntity> findByOwnerTypeAndOwnerIdAndCredentialTypeId(
            CredentialTargetScope ownerType, UUID ownerId, UUID credentialTypeId);

    long countByCredentialTypeId(UUID credentialTypeId);

    @Query(value = """
            SELECT * FROM credentials
            WHERE owner_type IN ('ORGANIZATION', 'TECHNICIAN')
              AND status = 'VERIFIED'
              AND expires_at IS NOT NULL
              AND expires_at <= :now
              AND expired_notified_at IS NULL
            ORDER BY expires_at ASC
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<CredentialEntity> lockExpiredVerifiedCredentials(
            @Param("now") Instant now,
            @Param("limit") int limit);

    @Query(value = """
            SELECT * FROM credentials
            WHERE owner_type IN ('ORGANIZATION', 'TECHNICIAN')
              AND status = 'VERIFIED'
              AND expires_at IS NOT NULL
              AND expires_at > :now
              AND expires_at <= :cutoff
              AND (renewal_reminder_stage = 0 OR renewal_reminder_stage > :thresholdDays)
            ORDER BY expires_at ASC
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<CredentialEntity> lockDueRenewalReminderCandidates(
            @Param("now") Instant now,
            @Param("cutoff") Instant cutoff,
            @Param("thresholdDays") int thresholdDays,
            @Param("limit") int limit);
}
