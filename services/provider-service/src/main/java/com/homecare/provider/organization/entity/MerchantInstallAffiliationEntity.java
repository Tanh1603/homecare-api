package com.homecare.provider.organization.entity;

import java.time.Instant;
import java.util.UUID;

import com.homecare.common.domain.EntityStatus;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(
        name = "merchant_install_affiliations",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_merchant_service_affiliation",
                columnNames = { "merchant_org_id", "service_org_id" }))
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MerchantInstallAffiliationEntity {

    @Id
    private UUID id;

    @Column(name = "merchant_org_id", nullable = false)
    private UUID merchantOrgId;

    @Column(name = "service_org_id", nullable = false)
    private UUID serviceOrgId;

    @Column(nullable = false, length = 24)
    @Builder.Default
    private String status = EntityStatus.ACTIVE.name();

    @Column(name = "created_by", nullable = false, length = 255)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "approved_at")
    private Instant approvedAt;
}
