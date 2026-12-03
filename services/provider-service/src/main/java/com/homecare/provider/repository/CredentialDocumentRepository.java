package com.homecare.provider.repository;

import com.homecare.provider.entity.CredentialDocumentEntity;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CredentialDocumentRepository extends JpaRepository<CredentialDocumentEntity, UUID> {

    List<CredentialDocumentEntity> findByCredentialIdOrderByCreatedAtAsc(UUID credentialId);

    List<CredentialDocumentEntity> findByCredentialIdInOrderByCreatedAtAsc(Collection<UUID> credentialIds);

    @Modifying
    @Query("delete from CredentialDocumentEntity d where d.credentialId = :credentialId")
    void deleteByCredentialId(@Param("credentialId") UUID credentialId);
}
