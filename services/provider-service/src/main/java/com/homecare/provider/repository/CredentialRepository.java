package com.homecare.provider.repository;

import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialTargetScope;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CredentialRepository extends JpaRepository<CredentialEntity, UUID> {

    List<CredentialEntity> findByOwnerTypeAndOwnerIdOrderByUpdatedAtDescCreatedAtDesc(
            CredentialTargetScope ownerType, UUID ownerId);

    Optional<CredentialEntity> findByOwnerTypeAndOwnerIdAndCredentialTypeId(
            CredentialTargetScope ownerType, UUID ownerId, UUID credentialTypeId);

    long countByCredentialTypeId(UUID credentialTypeId);

    @Query(value = """
            SELECT * FROM credentials
            WHERE owner_type = 'ORGANIZATION'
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
            WHERE owner_type = 'ORGANIZATION'
              AND status = 'VERIFIED'
              AND expires_at IS NOT NULL
              AND expires_at > :now
              AND expires_at <= :cutoff7d
              AND renewal_reminder_7d_sent_at IS NULL
            ORDER BY expires_at ASC
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<CredentialEntity> lockDue7DayRenewalReminders(
            @Param("now") Instant now,
            @Param("cutoff7d") Instant cutoff7d,
            @Param("limit") int limit);

    @Query(value = """
            SELECT * FROM credentials
            WHERE owner_type = 'ORGANIZATION'
              AND status = 'VERIFIED'
              AND expires_at IS NOT NULL
              AND expires_at > :cutoff7d
              AND expires_at <= :cutoff30d
              AND renewal_reminder_30d_sent_at IS NULL
            ORDER BY expires_at ASC
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<CredentialEntity> lockDue30DayRenewalReminders(
            @Param("cutoff7d") Instant cutoff7d,
            @Param("cutoff30d") Instant cutoff30d,
            @Param("limit") int limit);
}
