package com.homecare.provider.organization.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.homecare.provider.organization.entity.MerchantInstallAffiliationEntity;

public interface MerchantInstallAffiliationRepository extends JpaRepository<MerchantInstallAffiliationEntity, UUID> {
    boolean existsByMerchantOrgIdAndServiceOrgIdAndStatus(UUID merchantOrgId, UUID serviceOrgId, String status);

    Optional<MerchantInstallAffiliationEntity> findByMerchantOrgIdAndServiceOrgId(UUID merchantOrgId, UUID serviceOrgId);

    List<MerchantInstallAffiliationEntity> findByMerchantOrgIdAndStatusOrderByCreatedAtDesc(UUID merchantOrgId, String status);
}
