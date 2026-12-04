package com.homecare.provider.repository;

import com.homecare.provider.entity.ServiceCategoryFieldEntity;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ServiceCategoryFieldRepository extends JpaRepository<ServiceCategoryFieldEntity, UUID> {

    List<ServiceCategoryFieldEntity> findByCategoryIdOrderByDisplayOrderAscCodeAsc(UUID categoryId);

    List<ServiceCategoryFieldEntity> findByCategoryIdAndActiveTrueOrderByDisplayOrderAscCodeAsc(UUID categoryId);

    List<ServiceCategoryFieldEntity> findByCategoryIdInOrderByDisplayOrderAscCodeAsc(Collection<UUID> categoryIds);

    Optional<ServiceCategoryFieldEntity> findByIdAndCategoryId(UUID id, UUID categoryId);

    boolean existsByCategoryIdAndCodeIgnoreCase(UUID categoryId, String code);

    long countByCategoryId(UUID categoryId);
}
