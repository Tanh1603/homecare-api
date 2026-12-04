package com.homecare.provider.entity;

import com.homecare.persistence.audit.AuditedEntity;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.AttributeOverrides;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(
    name = "service_category_fields",
    uniqueConstraints = {
        @UniqueConstraint(name = "uk_service_category_fields_cat_code", columnNames = {"category_id", "code"})
    }
)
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
public class ServiceCategoryFieldEntity extends AuditedEntity {

    @Id
    private UUID id;

    @Column(name = "category_id", nullable = false)
    private UUID categoryId;

    @Column(nullable = false, length = 60)
    private String code;

    @Column(nullable = false, length = 120)
    private String label;

    @Column(name = "help_text", length = 300)
    private String helpText;

    @Enumerated(EnumType.STRING)
    @Column(name = "field_type", nullable = false, length = 20)
    private ServiceCategoryFieldType fieldType;

    @Column(nullable = false)
    @Builder.Default
    private boolean required = false;

    @Column(nullable = false)
    @Builder.Default
    private boolean filterable = false;

    @Column(nullable = false)
    @Builder.Default
    private boolean active = true;

    @Column(name = "display_order", nullable = false)
    @Builder.Default
    private int displayOrder = 0;

    @Column(length = 30)
    private String unit;

    @Column(name = "min_value", precision = 19, scale = 4)
    private BigDecimal minValue;

    @Column(name = "max_value", precision = 19, scale = 4)
    private BigDecimal maxValue;

    @Column(name = "max_length")
    private Integer maxLength;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    @Builder.Default
    private List<ServiceCategoryFieldOption> options = new ArrayList<>();

    @Version
    @Column(nullable = false, columnDefinition = "bigint default 0")
    private Long version;

    public static String normalizeCode(String rawCode) {
        return rawCode == null ? "" : rawCode.trim().toLowerCase(Locale.ROOT);
    }

    @PrePersist
    @PreUpdate
    void normalizeOnWrite() {
        if (this.options == null) {
            this.options = new ArrayList<>();
        }
        if (this.code != null) {
            this.code = normalizeCode(this.code);
        }
    }
}
