package com.homecare.provider.repository;

import com.homecare.provider.entity.CategoryRequirementEntity;
import com.homecare.provider.entity.CredentialTargetScope;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CategoryRequirementRepository extends JpaRepository<CategoryRequirementEntity, UUID> {

    List<CategoryRequirementEntity> findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(UUID categoryId);

    List<CategoryRequirementEntity> findByCategoryIdInOrderByDisplayOrderAscCreatedAtAsc(Collection<UUID> categoryIds);

    List<CategoryRequirementEntity> findByCredentialTypeId(UUID credentialTypeId);

    boolean existsByCategoryIdAndTargetScopeAndRequiredTrue(UUID categoryId, CredentialTargetScope targetScope);

    @Modifying
    @Query("delete from CategoryRequirementEntity r where r.categoryId = :categoryId")
    void deleteByCategoryId(@Param("categoryId") UUID categoryId);
}
