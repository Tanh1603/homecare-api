package com.homecare.provider.repository;

import com.homecare.provider.entity.ServiceOffering;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ServiceOfferingRepository extends JpaRepository<ServiceOffering, UUID> {
    @Query("""
        select s from ServiceOffering s where s.active = true
        and exists (select 1 from ProviderEntity p where p.id = s.providerId and p.status = 'ACTIVE')
        and exists (select 1 from ServiceCategoryEntity c where upper(c.code) = upper(s.category) and c.active = true)
        and (:category is null or lower(s.category) = lower(cast(:category as string)))
        and (:providerId is null or s.providerId = :providerId)
        and (:q is null or lower(s.name) like lower(concat('%', cast(:q as string), '%')))
        """)
    Page<ServiceOffering> search(String category, UUID providerId, String q, Pageable pageable);

    @Query("""
        select s from ServiceOffering s where (:category is null or lower(s.category) = lower(cast(:category as string)))
        and (:providerId is null or s.providerId = :providerId)
        and (:q is null or lower(s.name) like lower(concat('%', cast(:q as string), '%')))
        """)
    Page<ServiceOffering> searchIncludingInactive(String category, UUID providerId, String q, Pageable pageable);
    List<ServiceOffering> findByActiveTrueOrderByCreatedAtDesc();
    List<ServiceOffering> findByProviderIdAndActiveTrue(UUID providerId);
    long countByCategoryIgnoreCase(String category);

    @Query("""
        select upper(s.category), count(s) from ServiceOffering s
        where upper(s.category) in :codes
        group by upper(s.category)
        """)
    List<Object[]> countByCategoryCodes(@Param("codes") Collection<String> codes);
}
