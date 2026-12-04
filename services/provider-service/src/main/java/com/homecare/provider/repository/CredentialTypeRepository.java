package com.homecare.provider.repository;

import com.homecare.provider.entity.CredentialTypeEntity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CredentialTypeRepository extends JpaRepository<CredentialTypeEntity, UUID> {

    Optional<CredentialTypeEntity> findByCodeIgnoreCase(String code);

    boolean existsByCodeIgnoreCase(String code);

    @Query("""
        select ct from CredentialTypeEntity ct
        where (:active is null or ct.active = :active)
          and (:q is null
               or lower(ct.code) like lower(concat('%', cast(:q as string), '%'))
               or lower(ct.name) like lower(concat('%', cast(:q as string), '%')))
        order by ct.name asc, ct.code asc
        """)
    List<CredentialTypeEntity> search(@Param("q") String q, @Param("active") Boolean active);
}
