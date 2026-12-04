package com.homecare.provider.entity;

import com.homecare.persistence.audit.AuditedTimestampEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;

@Entity
@Table(
        name = "category_requirements",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_cat_req_cat_type_scope",
                columnNames = { "category_id", "credential_type_id", "target_scope" }))
@Getter
@Setter
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
public class CategoryRequirementEntity extends AuditedTimestampEntity {

    @Id
    private UUID id;

    @Column(name = "category_id", nullable = false)
    private UUID categoryId;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "credential_type_id", nullable = false)
    private CredentialTypeEntity credentialType;

    @Enumerated(EnumType.STRING)
    @Column(name = "target_scope", nullable = false, length = 20)
    @Builder.Default
    private CredentialTargetScope targetScope = CredentialTargetScope.ORGANIZATION;

    @Column(nullable = false)
    @Builder.Default
    private boolean required = true;

    @Column(name = "requires_expiry", nullable = false)
    @Builder.Default
    private boolean requiresExpiry = false;

    @Column(name = "display_order", nullable = false)
    @Builder.Default
    private int displayOrder = 0;
}
