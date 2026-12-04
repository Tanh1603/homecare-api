package com.homecare.provider.repository;

import com.homecare.provider.entity.ServiceCategoryEntity;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface ServiceCategoryRepository extends JpaRepository<ServiceCategoryEntity, UUID> {

    Optional<ServiceCategoryEntity> findByCodeIgnoreCase(String code);

    List<ServiceCategoryEntity> findByCodeIn(Collection<String> codes);

    boolean existsByCodeIgnoreCase(String code);

    List<ServiceCategoryEntity> findByActiveTrueOrderByDisplayOrderAscNameAsc();

    List<ServiceCategoryEntity> findAllByOrderByDisplayOrderAscNameAsc();

    @Query("""
        select c from ServiceCategoryEntity c
        where (:active is null or c.active = :active)
          and (:q is null
               or lower(c.code) like lower(concat('%', cast(:q as string), '%'))
               or lower(c.name) like lower(concat('%', cast(:q as string), '%')))
        order by c.displayOrder asc, c.name asc
        """)
    Page<ServiceCategoryEntity> searchAdmin(String q, Boolean active, Pageable pageable);
}
