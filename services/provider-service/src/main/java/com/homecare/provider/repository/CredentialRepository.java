package com.homecare.provider.repository;

import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialTargetScope;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CredentialRepository extends JpaRepository<CredentialEntity, UUID> {

    List<CredentialEntity> findByOwnerTypeAndOwnerIdOrderByUpdatedAtDescCreatedAtDesc(
            CredentialTargetScope ownerType, UUID ownerId);

    Optional<CredentialEntity> findByOwnerTypeAndOwnerIdAndCredentialTypeId(
            CredentialTargetScope ownerType, UUID ownerId, UUID credentialTypeId);

    long countByCredentialTypeId(UUID credentialTypeId);
}
