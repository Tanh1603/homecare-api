package com.homecare.provider.entity;

import com.homecare.persistence.audit.AuditedEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.util.Locale;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;

@Entity
@Table(
        name = "credential_types",
        uniqueConstraints = @UniqueConstraint(name = "uk_credential_types_code", columnNames = "code"))
@Getter
@Setter
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
public class CredentialTypeEntity extends AuditedEntity {

    @Id
    private UUID id;

    @Column(nullable = false, length = 60, unique = true)
    private String code;

    @Column(nullable = false, length = 150)
    private String name;

    @Column(length = 500)
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(name = "default_target_scope", nullable = false, length = 20)
    @Builder.Default
    private CredentialTargetScope defaultTargetScope = CredentialTargetScope.ORGANIZATION;

    @Column(name = "default_requires_expiry", nullable = false)
    @Builder.Default
    private boolean defaultRequiresExpiry = true;

    @Column(nullable = false)
    @Builder.Default
    private boolean active = true;

    public static String normalizeCode(String rawCode) {
        return rawCode == null ? "" : rawCode.trim().toUpperCase(Locale.ROOT);
    }
}
