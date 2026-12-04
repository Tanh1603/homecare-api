package com.homecare.provider.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "service_offerings")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ServiceOffering {

    @Id
    private UUID id;

    @Column(name = "provider_id", nullable = false)
    private UUID providerId;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private String category;

    @Column(length = 1000)
    private String description;

    @Column(name = "short_description", length = 300)
    private String shortDescription;

    @Column(name = "included_work", columnDefinition = "text")
    private String includedWork;

    @Column(name = "excluded_work", columnDefinition = "text")
    private String excludedWork;

    @Column(name = "preparation_notes", columnDefinition = "text")
    private String preparationNotes;

    @Column(name = "thumbnail_media_id")
    private UUID thumbnailMediaId;

    @Column(name = "thumbnail_url", length = 500)
    private String thumbnailUrl;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "gallery_media", nullable = false, columnDefinition = "jsonb")
    @Builder.Default
    private List<OfferingMediaItem> galleryMedia = new ArrayList<>();

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    @Builder.Default
    private Map<String, Object> attributes = new LinkedHashMap<>();

    @Enumerated(EnumType.STRING)
    @Column(name = "compatibility_mode", nullable = false, length = 30)
    @Builder.Default
    private CompatibilityMode compatibilityMode = CompatibilityMode.NOT_APPLICABLE;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "device_compatibility", nullable = false, columnDefinition = "jsonb")
    @Builder.Default
    private DeviceCompatibilitySpec deviceCompatibility = DeviceCompatibilitySpec.empty();

    @Column(name = "base_price", nullable = false)
    private long basePrice;

    @Enumerated(EnumType.STRING)
    @Column(name = "price_type", nullable = false, length = 30)
    @Builder.Default
    private ServicePriceType priceType = ServicePriceType.FIXED;

    @Column(name = "inspection_fee")
    private Long inspectionFee;

    @Enumerated(EnumType.STRING)
    @Column(name = "inspection_fee_policy", nullable = false, length = 30)
    @Builder.Default
    private InspectionFeePolicy inspectionFeePolicy = InspectionFeePolicy.NO_FEE;

    @Column(name = "inspection_fee_audit_flag", nullable = false)
    @Builder.Default
    private boolean inspectionFeeAuditFlag = false;

    @Column(name = "workmanship_duration_days", nullable = false)
    @Builder.Default
    private int workmanshipDurationDays = 7;

    @Column(name = "price_version", nullable = false)
    @Builder.Default
    private int priceVersion = 1;

    @Column(name = "estimated_duration_minutes", nullable = false)
    private int estimatedDurationMinutes;

    @Enumerated(EnumType.STRING)
    @Column(name = "publication_status", nullable = false, length = 20)
    private PublicationStatus publicationStatus;

    @Column(nullable = false)
    private boolean active;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public void transitionTo(PublicationStatus nextStatus) {
        this.publicationStatus = Objects.requireNonNull(nextStatus, "publicationStatus must not be null");
        this.active = (nextStatus == PublicationStatus.PUBLISHED);
    }

    public void setActive(boolean active) {
        transitionTo(active ? PublicationStatus.PUBLISHED : PublicationStatus.INACTIVE);
    }

    @PrePersist
    void normalizePublicationOnPersist() {
        if (this.publicationStatus == null) {
            this.publicationStatus = this.active ? PublicationStatus.PUBLISHED : PublicationStatus.DRAFT;
        }
        this.active = (this.publicationStatus == PublicationStatus.PUBLISHED);
        if (this.galleryMedia == null) {
            this.galleryMedia = new ArrayList<>();
        }
        if (this.attributes == null) {
            this.attributes = new LinkedHashMap<>();
        }
        if (this.compatibilityMode == null) {
            this.compatibilityMode = CompatibilityMode.NOT_APPLICABLE;
        }
        if (this.deviceCompatibility == null) {
            this.deviceCompatibility = DeviceCompatibilitySpec.empty();
        }
    }

    @PreUpdate
    void normalizePublicationOnUpdate() {
        if (this.publicationStatus == null) {
            this.publicationStatus = this.active ? PublicationStatus.PUBLISHED : PublicationStatus.INACTIVE;
        }
        this.active = (this.publicationStatus == PublicationStatus.PUBLISHED);
        if (this.galleryMedia == null) {
            this.galleryMedia = new ArrayList<>();
        }
        if (this.attributes == null) {
            this.attributes = new LinkedHashMap<>();
        }
        if (this.compatibilityMode == null) {
            this.compatibilityMode = CompatibilityMode.NOT_APPLICABLE;
        }
        if (this.deviceCompatibility == null) {
            this.deviceCompatibility = DeviceCompatibilitySpec.empty();
        }
    }
}
