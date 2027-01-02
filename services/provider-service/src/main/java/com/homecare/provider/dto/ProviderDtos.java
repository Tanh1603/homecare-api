package com.homecare.provider.dto;

import com.homecare.provider.entity.CompatibilityEvaluationStatus;
import com.homecare.provider.entity.CompatibilityMode;
import com.homecare.provider.entity.DeviceCompatibilitySpec;
import com.homecare.provider.entity.InspectionFeePolicy;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ServiceCategoryFieldType;
import com.homecare.provider.entity.ServicePriceType;
import jakarta.validation.constraints.NotNull;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.NoArgsConstructor;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class ProviderDtos {

    public record DeviceCompatibilityCheckRequest(
            String deviceType,
            String brand,
            String model,
            Map<String, Object> specs) {}

    public record DeviceCompatibilityCheckResponse(
            CompatibilityEvaluationStatus status,
            List<String> reasons,
            List<String> missingSpecKeys) {}

    public record OfferingAttributeDetailDto(
            String code,
            String label,
            ServiceCategoryFieldType fieldType,
            Object value,
            String displayValue,
            String unit) {}

    public record OfferingMediaItemDto(UUID mediaId, String url, int displayOrder) {}

    public record OfferingPublishReadinessResponse(
            UUID offeringId,
            PublicationStatus publicationStatus,
            boolean readyToPublish,
            List<String> blockingReasons) {}

    @Builder
    public record OfferingInput(UUID providerId,
            @Pattern(regexp = ".*\\S.*") @Size(max = 255) String name,
            @Pattern(regexp = ".*\\S.*") @Size(max = 255) String category,
            @Size(max = 1000) String description,
            @PositiveOrZero Long basePrice,
            @Positive Integer estimatedDurationMinutes,
            Boolean active,
            ServicePriceType priceType,
            @PositiveOrZero Long inspectionFee,
            InspectionFeePolicy inspectionFeePolicy,
            @PositiveOrZero Integer workmanshipDurationDays,
            PublicationStatus publicationStatus,
            @Size(max = 300) String shortDescription,
            @Size(max = 4000) String includedWork,
            @Size(max = 4000) String excludedWork,
            @Size(max = 2000) String preparationNotes,
            UUID thumbnailMediaId,
            @Size(max = 1024) String thumbnailUrl,
            Boolean clearThumbnail,
            List<UUID> galleryMediaIds,
            Map<String, Object> attributes,
            CompatibilityMode compatibilityMode,
            DeviceCompatibilitySpec deviceCompatibility) {}

    public record CoverageAreaItem(
            @NotBlank String locationCode,
            @Pattern(regexp = "PROVINCE|WARD") @NotBlank String level,
            Boolean active) {}

    public record UpsertServiceCoverageRequest(
            @NotNull List<CoverageAreaItem> areas) {
    }

    public record TechnicianInput(UUID providerId,
            @Pattern(regexp = ".*\\S.*") @Size(max = 255) String profileId,
            @Pattern(regexp = ".*\\S.*") @Size(max = 255) String fullName,
            @Size(min = 1) List<@NotBlank String> specialties,
            @PositiveOrZero Integer experienceYears,
            @Pattern(regexp = "ACTIVE|INACTIVE") String status,
            List<@NotBlank String> serviceAreaCodes) {
        public TechnicianInput(UUID providerId, String profileId, String fullName,
                List<String> specialties, Integer experienceYears, String status) {
            this(providerId, profileId, fullName, specialties, experienceYears, status, null);
        }
    }

    @Builder
    public record ProviderInput(
            @Pattern(regexp = ".*\\S.*") @Size(max = 255) String name,
            @Size(max = 1000) String description,
            @Pattern(regexp = ".*\\S.*") @Size(max = 255) String city,
            @Pattern(regexp = ".*\\S.*") @Size(max = 255) String phone,
            UUID logoMediaId,
            Boolean clearLogo,
            UUID coverMediaId,
            Boolean clearCover,
            @Size(max = 300) String shortIntro,
            @Size(max = 4000) String detailedDescription,
            @Size(max = 50) String publicPhone,
            @Size(max = 255) String publicEmail,
            @PositiveOrZero Integer bufferPrepMinutes,
            @PositiveOrZero Integer bufferTravelMinutes,
            @PositiveOrZero Integer bufferCleanupMinutes) {}

    @Builder
    public record ServiceOfferingResponse(
            UUID id,
            UUID providerId,
            String providerName,
            String name,
            String category,
            String description,
            long basePrice,
            int estimatedDurationMinutes,
            boolean active,
            ServicePriceType priceType,
            Long inspectionFee,
            InspectionFeePolicy inspectionFeePolicy,
            boolean inspectionFeeAuditFlag,
            String inspectionFeeWarning,
            int workmanshipDurationDays,
            int priceVersion,
            List<CoverageAreaItem> coverageAreas,
            PublicationStatus publicationStatus,
            String shortDescription,
            String includedWork,
            String excludedWork,
            String preparationNotes,
            UUID thumbnailMediaId,
            String thumbnailUrl,
            List<OfferingMediaItemDto> galleryMedia,
            Map<String, Object> attributes,
            List<OfferingAttributeDetailDto> attributeDetails,
            CompatibilityMode compatibilityMode,
            DeviceCompatibilitySpec deviceCompatibility,
            double providerRatingAvg,
            int providerReviewCount) {}

    public record VerifiedCategoryBadge(String code, String name) {}

    public record ProviderManageProfileResponse(
            UUID id,
            UUID organizationId,
            String name,
            String city,
            String description,
            UUID logoMediaId,
            String logoUrl,
            UUID coverMediaId,
            String coverUrl,
            String shortIntro,
            String detailedDescription,
            String publicPhone,
            String publicEmail,
            boolean identityVerified,
            List<VerifiedCategoryBadge> verifiedCategories,
            int coverageAreasCount,
            int publishedOfferingsCount,
            double ratingAvg,
            int reviewCount,
            String status,
            int completenessPercent,
            List<String> missingProfileFields,
            Long version,
            Integer bufferPrepMinutes,
            Integer bufferTravelMinutes,
            Integer bufferCleanupMinutes,
            int effectiveBufferPrepMinutes,
            int effectiveBufferTravelMinutes,
            int effectiveBufferCleanupMinutes) {
        public ProviderManageProfileResponse(
                UUID id, UUID organizationId, String name, String city, String description,
                UUID logoMediaId, String logoUrl, UUID coverMediaId, String coverUrl,
                String shortIntro, String detailedDescription, String publicPhone, String publicEmail,
                boolean identityVerified, List<VerifiedCategoryBadge> verifiedCategories,
                int coverageAreasCount, int publishedOfferingsCount, double ratingAvg, int reviewCount,
                String status, int completenessPercent, List<String> missingProfileFields, Long version) {
            this(id, organizationId, name, city, description, logoMediaId, logoUrl, coverMediaId, coverUrl,
                    shortIntro, detailedDescription, publicPhone, publicEmail, identityVerified,
                    verifiedCategories, coverageAreasCount, publishedOfferingsCount, ratingAvg, reviewCount,
                    status, completenessPercent, missingProfileFields, version,
                    null, null, null, 10, 15, 5);
        }
    }

    @Builder
    public record ProviderResponse(
            UUID id,
            String name,
            String description,
            String city,
            String phone,
            double ratingAvg,
            int reviewCount,
            String status,
            String logoUrl,
            String coverUrl,
            String shortIntro,
            String detailedDescription,
            String publicPhone,
            String publicEmail,
            boolean identityVerified,
            List<VerifiedCategoryBadge> verifiedCategories,
            List<CoverageAreaItem> coverageAreas,
            Integer bufferPrepMinutes,
            Integer bufferTravelMinutes,
            Integer bufferCleanupMinutes) {}

    public record UpdateTechnicianOnlineStatusRequest(
            @NotNull Boolean online) {
    }

    public record TechnicianResponse(
            UUID id,
            String profileId,
            UUID providerId,
            String fullName,
            List<String> specialties,
            int experienceYears,
            double ratingAvg,
            int activeAllocations,
            String status,
            boolean isOnline,
            List<String> serviceAreaCodes) {
        public TechnicianResponse(UUID id, String profileId, UUID providerId, String fullName,
                List<String> specialties, int experienceYears, double ratingAvg, int activeAllocations,
                String status, boolean isOnline) {
            this(id, profileId, providerId, fullName, specialties, experienceYears, ratingAvg,
                    activeAllocations, status, isOnline, List.of());
        }
    }

    public record ScheduleWindowResponse(
            UUID id,
            UUID technicianId,
            Instant startsAt,
            Instant endsAt,
            String status,
            UUID allocatedBookingId,
            Long version,
            String source) {}

    public record CreateScheduleWindowRequest(
            @NotNull Instant startsAt,
            @NotNull Instant endsAt) {
    }

    public record UpdateScheduleWindowRequest(
            Instant startsAt,
            Instant endsAt,
            String status) {
    }

    public enum AvailabilityReason {
        AVAILABLE,
        OUTSIDE_OPERATING_HOURS,
        NO_AVAILABLE_TECHNICIAN,
        OUT_OF_COVERAGE,
        PROVIDER_INELIGIBLE
    }

    public record OperatingBounds(
            String earliestStart,
            String latestEnd) {
    }

    public record RequestedWindowStatus(
            OffsetDateTime startsAt,
            OffsetDateTime endsAt,
            boolean available,
            AvailabilityReason reason) {
    }

    public record SuggestedWindow(
            OffsetDateTime startsAt,
            OffsetDateTime endsAt) {
    }

    public record ServiceAvailabilityResponse(
            UUID serviceId,
            UUID providerId,
            String timezone,
            LocalDate date,
            boolean coverageMatched,
            int durationMinutes,
            OperatingBounds operatingBounds,
            RequestedWindowStatus requestedWindow,
            List<SuggestedWindow> suggestedWindows) {
    }
}
