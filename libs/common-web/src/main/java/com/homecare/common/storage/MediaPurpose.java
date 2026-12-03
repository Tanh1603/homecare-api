package com.homecare.common.storage;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Technical media policy defining visibility, immutability, bucket, size and image bounds.
 * Domain services own business semantics; Media Service enforces technical storage & validation policies.
 */
public enum MediaPurpose {

    PRIVATE_DOCUMENT(
            Visibility.PRIVATE,
            true,
            "organization-evidence",
            10L * 1024 * 1024,
            Set.of("application/pdf", "image/jpeg", "image/png", "image/webp"),
            6000,
            6000,
            25_000_000L),
    PRIVATE_EVIDENCE(
            Visibility.PRIVATE,
            true,
            "booking-work-evidence",
            5L * 1024 * 1024,
            Set.of("application/pdf", "image/jpeg", "image/png", "image/webp"),
            4096,
            4096,
            16_777_216L),
    PRIVATE_IMAGE(
            Visibility.PRIVATE,
            true,
            "booking-work-evidence",
            5L * 1024 * 1024,
            Set.of("image/jpeg", "image/png", "image/webp"),
            4096,
            4096,
            16_777_216L),
    PUBLIC_IMAGE(
            Visibility.PUBLIC,
            false,
            "public-catalog",
            5L * 1024 * 1024,
            Set.of("image/jpeg", "image/png", "image/webp"),
            4096,
            4096,
            16_777_216L),
    PUBLIC_AVATAR(
            Visibility.PUBLIC,
            false,
            "public-catalog",
            3L * 1024 * 1024,
            Set.of("image/jpeg", "image/png", "image/webp"),
            2048,
            2048,
            4_194_304L);

    private static final Map<String, MediaPurpose> LEGACY_ALIASES = Map.ofEntries(
            Map.entry("ORG_LEGAL_EVIDENCE", PRIVATE_DOCUMENT),
            Map.entry("ORG_APPEAL_EVIDENCE", PRIVATE_DOCUMENT),
            Map.entry("PROVIDER_QUALIFICATION", PRIVATE_DOCUMENT),
            Map.entry("DISPUTE_EVIDENCE", PRIVATE_EVIDENCE),
            Map.entry("WARRANTY_EVIDENCE", PRIVATE_EVIDENCE),
            Map.entry("BOOKING_WORK_EVIDENCE", PRIVATE_IMAGE),
            Map.entry("BOOKING_NO_SHOW_EVIDENCE", PRIVATE_IMAGE),
            Map.entry("SERVICE_REQUEST_ATTACHMENT", PRIVATE_IMAGE),
            Map.entry("CATALOG_PRODUCT_IMAGE", PUBLIC_IMAGE),
            Map.entry("ORG_LOGO", PUBLIC_AVATAR),
            Map.entry("USER_AVATAR", PUBLIC_AVATAR));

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
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        MediaPurpose legacy = LEGACY_ALIASES.get(normalized);
        if (legacy != null) {
            return legacy;
        }
        try {
            return MediaPurpose.valueOf(normalized);
        } catch (IllegalArgumentException ex) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Unsupported media purpose: " + raw);
        }
    }
}
