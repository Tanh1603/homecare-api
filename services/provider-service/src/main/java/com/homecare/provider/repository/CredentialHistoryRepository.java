package com.homecare.provider.repository;

import com.homecare.provider.entity.CredentialHistoryEntity;
import com.homecare.provider.entity.CredentialTargetScope;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CredentialHistoryRepository extends JpaRepository<CredentialHistoryEntity, UUID> {

    List<CredentialHistoryEntity> findByCredentialIdOrderByOccurredAtDesc(UUID credentialId);

    List<CredentialHistoryEntity> findByOwnerTypeAndOwnerIdOrderByOccurredAtDesc(
            CredentialTargetScope ownerType, UUID ownerId);

    boolean existsByCredentialIdAndEventTypeIn(UUID credentialId, Collection<String> eventTypes);

    void deleteByCredentialId(UUID credentialId);
}
