package com.homecare.media.entity;

import com.homecare.common.storage.MediaPurpose;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

@Entity
@EntityListeners(AuditingEntityListener.class)
@Table(name = "media_assets")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MediaAssetEntity {

    public enum MediaStatus {
        PENDING,
        VERIFIED,
        RESERVED,
        ATTACHED,
        RECONCILIATION_REQUIRED,
        CANCELLED,
        EXPIRED,
        DELETE_PENDING,
        DELETED
    }

    @Id
    private UUID id;

    @Column(name = "uploader_user_id", nullable = false, length = 255)
    private String uploaderUserId;

    @Column(name = "organization_id")
    private UUID organizationId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 64)
    private MediaPurpose purpose;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private MediaPurpose.Visibility visibility;

    @Column(nullable = false)
    private boolean immutable;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private MediaStatus status;

    @Column(nullable = false, length = 120)
    private String bucket;

    @Column(name = "object_key", nullable = false, length = 500)
    private String objectKey;

    @Column(name = "staging_bucket", length = 120)
    private String stagingBucket;

    @Column(name = "staging_object_key", length = 500)
    private String stagingObjectKey;

    @Column(name = "public_url", length = 500)
    private String publicUrl;

    @Column(name = "original_file_name", nullable = false, length = 255)
    private String originalFileName;

    @Column(name = "declared_content_type", nullable = false, length = 100)
    private String declaredContentType;

    @Column(name = "detected_content_type", length = 100)
    private String detectedContentType;

    @Column(name = "expected_size_bytes")
    private Long expectedSizeBytes;

    @Column(name = "size_bytes")
    private Long sizeBytes;

    @Column(length = 64)
    private String sha256;

    @Column(name = "reservation_id")
    private UUID reservationId;

    @Column(name = "owner_service", length = 64)
    private String ownerService;

    @Column(name = "owner_entity_type", length = 64)
    private String ownerEntityType;

    @Column(name = "owner_entity_id", length = 120)
    private String ownerEntityId;

    @Column(name = "upload_url_expires_at", nullable = false)
    private Instant uploadUrlExpiresAt;

    @Column(name = "reservation_expires_at")
    private Instant reservationExpiresAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "delete_after")
    private Instant deleteAfter;

    @Column(name = "delete_attempts", nullable = false)
    @Builder.Default
    private int deleteAttempts = 0;

    @Column(name = "last_delete_error", length = 500)
    private String lastDeleteError;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @LastModifiedDate
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(nullable = false)
    private long version;
}
