package com.homecare.provider.repository;

import com.homecare.provider.entity.CredentialHistoryEntity;
import com.homecare.provider.entity.CredentialTargetScope;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CredentialHistoryRepository extends JpaRepository<CredentialHistoryEntity, UUID> {

    List<CredentialHistoryEntity> findByCredentialIdOrderByOccurredAtDesc(UUID credentialId);

    List<CredentialHistoryEntity> findByOwnerTypeAndOwnerIdOrderByOccurredAtDesc(
            CredentialTargetScope ownerType, UUID ownerId);

    List<CredentialHistoryEntity> findByOwnerTypeAndOwnerIdInOrderByOccurredAtDesc(
            CredentialTargetScope ownerType, Collection<UUID> ownerIds);

    boolean existsByCredentialIdAndEventTypeIn(UUID credentialId, Collection<String> eventTypes);

    @Query("""
            select distinct h.credentialId from CredentialHistoryEntity h
            where h.credentialId in :credentialIds
              and h.eventType in :eventTypes
            """)
    Set<UUID> findCredentialIdsWithHistoryEventTypes(
            @Param("credentialIds") Collection<UUID> credentialIds,
            @Param("eventTypes") Collection<String> eventTypes);

    void deleteByCredentialId(UUID credentialId);
}
