package com.homecare.common.storage;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import java.util.Set;

/**
 * Policy definition per media upload purpose: visibility, mutability, bucket, size and image bounds.
 */
public enum MediaPurpose {

    ORG_LEGAL_EVIDENCE(
            Visibility.PRIVATE,
            true,
            "organization-evidence",
            10L * 1024 * 1024,
            Set.of("application/pdf", "image/jpeg", "image/png", "image/webp"),
            6000,
            6000,
            25_000_000L),
    ORG_APPEAL_EVIDENCE(
            Visibility.PRIVATE,
            true,
            "organization-evidence",
            10L * 1024 * 1024,
            Set.of("application/pdf", "image/jpeg", "image/png", "image/webp"),
            6000,
            6000,
            25_000_000L),
    PROVIDER_QUALIFICATION(
            Visibility.PRIVATE,
            true,
            "organization-evidence",
            10L * 1024 * 1024,
            Set.of("application/pdf", "image/jpeg", "image/png", "image/webp"),
            6000,
            6000,
            25_000_000L),
    BOOKING_WORK_EVIDENCE(
            Visibility.PRIVATE,
            true,
            "booking-work-evidence",
            5L * 1024 * 1024,
            Set.of("image/jpeg", "image/png", "image/webp"),
            4096,
            4096,
            16_777_216L),
    BOOKING_NO_SHOW_EVIDENCE(
            Visibility.PRIVATE,
            true,
            "booking-work-evidence",
            5L * 1024 * 1024,
            Set.of("image/jpeg", "image/png", "image/webp"),
            4096,
            4096,
            16_777_216L),
    DISPUTE_EVIDENCE(
            Visibility.PRIVATE,
            true,
            "booking-work-evidence",
            5L * 1024 * 1024,
            Set.of("application/pdf", "image/jpeg", "image/png", "image/webp"),
            4096,
            4096,
            16_777_216L),
    WARRANTY_EVIDENCE(
            Visibility.PRIVATE,
            true,
            "booking-work-evidence",
            5L * 1024 * 1024,
            Set.of("application/pdf", "image/jpeg", "image/png", "image/webp"),
            4096,
            4096,
            16_777_216L),
    CATALOG_PRODUCT_IMAGE(
            Visibility.PUBLIC,
            false,
            "public-catalog",
            5L * 1024 * 1024,
            Set.of("image/jpeg", "image/png", "image/webp"),
            4096,
            4096,
            16_777_216L),
    ORG_LOGO(
            Visibility.PUBLIC,
            false,
            "public-catalog",
            3L * 1024 * 1024,
            Set.of("image/jpeg", "image/png", "image/webp"),
            2048,
            2048,
            4_194_304L),
    USER_AVATAR(
            Visibility.PUBLIC,
            false,
            "public-catalog",
            3L * 1024 * 1024,
            Set.of("image/jpeg", "image/png", "image/webp"),
            2048,
            2048,
            4_194_304L);

    public enum Visibility {
        PRIVATE,
        PUBLIC
    }

    private final Visibility visibility;
    private final boolean immutable;
    private final String defaultBucket;
    private final long maxSizeBytes;
    private final Set<String> allowedMimeTypes;
    private final int maxWidth;
    private final int maxHeight;
    private final long maxPixels;

    MediaPurpose(
            Visibility visibility,
            boolean immutable,
            String defaultBucket,
            long maxSizeBytes,
            Set<String> allowedMimeTypes,
            int maxWidth,
            int maxHeight,
            long maxPixels) {
        this.visibility = visibility;
        this.immutable = immutable;
        this.defaultBucket = defaultBucket;
        this.maxSizeBytes = maxSizeBytes;
        this.allowedMimeTypes = allowedMimeTypes;
        this.maxWidth = maxWidth;
        this.maxHeight = maxHeight;
        this.maxPixels = maxPixels;
    }

    public Visibility visibility() {
        return visibility;
    }

    public boolean isPublic() {
        return visibility == Visibility.PUBLIC;
    }

    public boolean immutable() {
        return immutable;
    }

    public String defaultBucket() {
        return defaultBucket;
    }

    public long maxSizeBytes() {
        return maxSizeBytes;
    }

    public Set<String> allowedMimeTypes() {
        return allowedMimeTypes;
    }

    public int maxWidth() {
        return maxWidth;
    }

    public int maxHeight() {
        return maxHeight;
    }

    public long maxPixels() {
        return maxPixels;
    }

    public static MediaPurpose fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Media purpose is required.");
        }
        try {
            return MediaPurpose.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Unsupported media purpose: " + raw);
        }
    }
}
