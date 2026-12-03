package com.homecare.provider.repository;

import com.homecare.provider.entity.CategoryQualificationEntity;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CategoryQualificationRepository extends JpaRepository<CategoryQualificationEntity, UUID> {

    Optional<CategoryQualificationEntity> findByProviderIdAndCategoryIgnoreCase(UUID providerId, String category);

    List<CategoryQualificationEntity> findByProviderId(UUID providerId);

    long countByCategoryIgnoreCase(String category);

    @Query("""
        select upper(q.category), count(q) from CategoryQualificationEntity q
        where upper(q.category) in :codes
        group by upper(q.category)
        """)
    List<Object[]> countByCategoryCodes(@Param("codes") Collection<String> codes);
}
