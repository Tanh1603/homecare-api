package com.homecare.provider.entity;

import com.homecare.persistence.audit.AuditedEntity;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.AttributeOverrides;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.util.Locale;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;

@Entity
@Table(name = "service_categories")
@AttributeOverrides({
    @AttributeOverride(name = "createdAt", column = @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "timestamp with time zone default current_timestamp")),
    @AttributeOverride(name = "updatedAt", column = @Column(name = "updated_at", nullable = false, columnDefinition = "timestamp with time zone default current_timestamp")),
    @AttributeOverride(name = "createdBy", column = @Column(name = "created_by", length = 100, updatable = false)),
    @AttributeOverride(name = "updatedBy", column = @Column(name = "updated_by", length = 100))
})
@Getter
@Setter
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
public class ServiceCategoryEntity extends AuditedEntity {

    @Id
    private UUID id;

    @Column(nullable = false, unique = true, length = 50)
    private String code;

    @Column(nullable = false, length = 120)
    private String name;

    @Column(length = 500)
    private String description;

    @Column(name = "thumbnail_media_id")
    private UUID thumbnailMediaId;

    @Column(name = "thumbnail_url", length = 500)
    private String thumbnailUrl;

    @Column(name = "icon_name", length = 60)
    private String iconName;

    @Column(name = "display_order", nullable = false)
    @Builder.Default
    private int displayOrder = 0;

    @Column(nullable = false)
    @Builder.Default
    private boolean active = true;

    @Column(name = "requires_qualification", nullable = false)
    @Builder.Default
    private boolean requiresQualification = false;

    @Enumerated(EnumType.STRING)
    @Column(name = "risk_level", nullable = false, length = 20, columnDefinition = "varchar(20) default 'LOW'")
    @Builder.Default
    private CategoryRiskLevel riskLevel = CategoryRiskLevel.LOW;

    @Column(name = "policy_version", nullable = false, columnDefinition = "integer default 1")
    @Builder.Default
    private int policyVersion = 1;

    @Version
    @Column(nullable = false, columnDefinition = "bigint default 0")
    private Long version;

    @Column(name = "min_workmanship_days", nullable = false)
    @Builder.Default
    private int minWorkmanshipDays = 7;

    @Column(name = "max_workmanship_days", nullable = false)
    @Builder.Default
    private int maxWorkmanshipDays = 90;

    @Column(name = "default_workmanship_days", nullable = false)
    @Builder.Default
    private int defaultWorkmanshipDays = 30;

    public boolean isValidWorkmanshipDays(int days) {
        return days >= minWorkmanshipDays && days <= maxWorkmanshipDays;
    }

    public static String normalizeCode(String rawCode) {
        return rawCode == null ? "" : rawCode.trim().toUpperCase(Locale.ROOT);
    }
}
