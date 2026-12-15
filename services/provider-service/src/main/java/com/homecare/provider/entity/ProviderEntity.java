package com.homecare.provider.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "providers")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProviderEntity {

    @Id
    private UUID id;

    @Column(name = "organization_id", nullable = false)
    private UUID organizationId;

    @Column(name = "owner_profile_id", nullable = false)
    @Builder.Default
    private String ownerProfileId = "demo-organization";

    @Column(nullable = false)
    private String name;

    @Column(length = 1000)
    private String description;

    @Column(nullable = false)
    private String city;

    @Column(nullable = false)
    private String phone;

    @Column(name = "logo_media_id")
    private UUID logoMediaId;

    @Column(name = "logo_url", length = 500)
    private String logoUrl;

    @Column(name = "cover_media_id")
    private UUID coverMediaId;

    @Column(name = "cover_url", length = 500)
    private String coverUrl;

    @Column(name = "short_intro", length = 300)
    private String shortIntro;

    @Column(name = "detailed_description", columnDefinition = "text")
    private String detailedDescription;

    @Column(name = "public_phone", length = 50)
    private String publicPhone;

    @Column(name = "public_email", length = 255)
    private String publicEmail;

    @Column(name = "rating_avg", nullable = false)
    private double ratingAvg;

    @Column(name = "review_count", nullable = false)
    @Builder.Default
    private int reviewCount = 0;

    @Column(name = "rating_calculated_at")
    private Instant ratingCalculatedAt;

    @Column(name = "rating_revision", nullable = false)
    @Builder.Default
    private long ratingRevision = 0L;

    @Column(name = "buffer_prep_minutes")
    private Integer bufferPrepMinutes;

    @Column(name = "buffer_travel_minutes")
    private Integer bufferTravelMinutes;

    @Column(name = "buffer_cleanup_minutes")
    private Integer bufferCleanupMinutes;

    @Column(nullable = false)
    private String status;

    @Version
    private Long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
}
