package com.homecare.provider.repository;

import com.homecare.provider.entity.ServiceOffering;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ServiceOfferingRepository extends JpaRepository<ServiceOffering, UUID> {
    @Query("""
        select s from ServiceOffering s
        join ServiceCategoryEntity c on upper(c.code) = upper(s.category)
        where s.active = true
        and s.deletedAt is null
        and c.active = true
        and exists (select 1 from ProviderEntity p where p.id = s.providerId and p.status = 'ACTIVE')
        and (
            (c.requiresQualification = false
             and not exists (select 1 from CategoryRequirementEntity r0 where r0.categoryId = c.id and r0.required = true))
            or (
                exists (select 1 from CategoryRequirementEntity r1 where r1.categoryId = c.id and r1.required = true)
                and not exists (
                    select 1 from CategoryRequirementEntity req
                    where req.categoryId = c.id and req.required = true
                      and (
                          req.targetScope <> com.homecare.provider.entity.CredentialTargetScope.ORGANIZATION
                          or not exists (
                              select 1 from CredentialEntity cred
                              where cred.ownerType = com.homecare.provider.entity.CredentialTargetScope.ORGANIZATION
                                and cred.ownerId = s.providerId
                                and cred.credentialType.id = req.credentialType.id
                                and cred.status = com.homecare.provider.entity.CredentialStatus.VERIFIED
                                and (cred.expiresAt is null or cred.expiresAt > :now)
                                and (req.requiresExpiry = false or cred.expiresAt is not null)
                                and exists (select 1 from CredentialDocumentEntity doc where doc.credentialId = cred.id)
                          )
                      )
                )
            )
        )
        and (:category is null or lower(s.category) = lower(cast(:category as string)))
        and (:providerId is null or s.providerId = :providerId)
        and (:q is null or lower(s.name) like lower(concat('%', cast(:q as string), '%')))
        """)
    Page<ServiceOffering> search(
            @Param("category") String category,
            @Param("providerId") UUID providerId,
            @Param("q") String q,
            @Param("now") Instant now,
            Pageable pageable);

    @Query("""
        select s from ServiceOffering s
        where s.deletedAt is null
        and (:category is null or lower(s.category) = lower(cast(:category as string)))
        and (:providerId is null or s.providerId = :providerId)
        and (:q is null or lower(s.name) like lower(concat('%', cast(:q as string), '%')))
        """)
    Page<ServiceOffering> searchIncludingInactive(String category, UUID providerId, String q, Pageable pageable);

    Optional<ServiceOffering> findByIdAndDeletedAtIsNull(UUID id);

    List<ServiceOffering> findByActiveTrueOrderByCreatedAtDesc();

    List<ServiceOffering> findByProviderIdAndActiveTrue(UUID providerId);

    List<ServiceOffering> findByProviderIdInAndActiveTrue(Collection<UUID> providerIds);

    List<ServiceOffering> findByCategoryIgnoreCaseAndActiveTrue(String category);

    @Query("""
        select count(s) from ServiceOffering s
        where upper(s.category) = upper(:category)
          and s.deletedAt is null
        """)
    long countByCategoryIgnoreCase(@Param("category") String category);

    @Query("""
        select upper(s.category), count(s) from ServiceOffering s
        where upper(s.category) in :codes
          and s.deletedAt is null
        group by upper(s.category)
        """)
    List<Object[]> countByCategoryCodes(@Param("codes") Collection<String> codes);
}
