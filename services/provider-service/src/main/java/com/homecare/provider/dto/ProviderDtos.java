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
import java.util.List;
import java.util.Map;
import java.util.UUID;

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
            Boolean clearThumbnail,
            List<UUID> galleryMediaIds,
            Map<String, Object> attributes,
            CompatibilityMode compatibilityMode,
            DeviceCompatibilitySpec deviceCompatibility) {
        public OfferingInput(UUID providerId,
                String name,
                String category,
                String description,
                Long basePrice,
                Integer estimatedDurationMinutes,
                Boolean active,
                ServicePriceType priceType,
                Long inspectionFee,
                InspectionFeePolicy inspectionFeePolicy,
                Integer workmanshipDurationDays,
                PublicationStatus publicationStatus,
                String shortDescription,
                String includedWork,
                String excludedWork,
                String preparationNotes,
                UUID thumbnailMediaId,
                Boolean clearThumbnail,
                List<UUID> galleryMediaIds,
                Map<String, Object> attributes) {
            this(providerId, name, category, description, basePrice, estimatedDurationMinutes, active,
                    priceType, inspectionFee, inspectionFeePolicy, workmanshipDurationDays,
                    publicationStatus, shortDescription, includedWork, excludedWork, preparationNotes,
                    thumbnailMediaId, clearThumbnail, galleryMediaIds, attributes, null, null);
        }

        public OfferingInput(UUID providerId,
                String name,
                String category,
                String description,
                Long basePrice,
                Integer estimatedDurationMinutes,
                Boolean active,
                ServicePriceType priceType,
                Long inspectionFee,
                InspectionFeePolicy inspectionFeePolicy,
                Integer workmanshipDurationDays,
                PublicationStatus publicationStatus,
                String shortDescription,
                String includedWork,
                String excludedWork,
                String preparationNotes,
                UUID thumbnailMediaId,
                Boolean clearThumbnail,
                List<UUID> galleryMediaIds) {
            this(providerId, name, category, description, basePrice, estimatedDurationMinutes, active,
                    priceType, inspectionFee, inspectionFeePolicy, workmanshipDurationDays,
                    publicationStatus, shortDescription, includedWork, excludedWork, preparationNotes,
                    thumbnailMediaId, clearThumbnail, galleryMediaIds, null);
        }

        public OfferingInput(UUID providerId,
                String name,
                String category,
                String description,
                Long basePrice,
                Integer estimatedDurationMinutes,
                Boolean active,
                ServicePriceType priceType,
                Long inspectionFee,
                InspectionFeePolicy inspectionFeePolicy,
                Integer workmanshipDurationDays) {
            this(providerId, name, category, description, basePrice, estimatedDurationMinutes, active,
                    priceType, inspectionFee, inspectionFeePolicy, workmanshipDurationDays,
                    null, null, null, null, null, null, null, null, null);
        }

        public OfferingInput(UUID providerId,
                String name,
                String category,
                String description,
                Long basePrice,
                Integer estimatedDurationMinutes,
                Boolean active,
                ServicePriceType priceType,
                Long inspectionFee) {
            this(providerId, name, category, description, basePrice, estimatedDurationMinutes, active,
                    priceType, inspectionFee, null, null, null, null, null, null, null, null, null, null, null);
        }

        public OfferingInput(UUID providerId,
                String name,
                String category,
                String description,
                Long basePrice,
                Integer estimatedDurationMinutes,
                Boolean active) {
            this(providerId, name, category, description, basePrice, estimatedDurationMinutes, active,
                    null, null, null, null, null, null, null, null, null, null, null, null, null);
        }
    }

    public record CoverageAreaItem(
            @NotBlank String locationCode,
            @Pattern(regexp = "PROVINCE|WARD") @NotBlank String level,
            Boolean active) {
        public CoverageAreaItem(String locationCode, String level) {
            this(locationCode, level, true);
        }
    }

    public record UpsertServiceCoverageRequest(
            @NotNull List<CoverageAreaItem> areas) {
    }

    public record TechnicianInput(UUID providerId,
            @Pattern(regexp = ".*\\S.*") @Size(max = 255) String profileId,
            @Pattern(regexp = ".*\\S.*") @Size(max = 255) String fullName,
            @Size(min = 1) List<@NotBlank String> specialties,
            @PositiveOrZero Integer experienceYears,
            @Pattern(regexp = "ACTIVE|INACTIVE") String status) {}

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
            @Size(max = 255) String publicEmail) {
        public ProviderInput(String name, String description, String city, String phone) {
            this(name, description, city, phone, null, null, null, null, null, null, null, null);
        }
    }

    private ProviderDtos() {
    }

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
            DeviceCompatibilitySpec deviceCompatibility) {
        public ServiceOfferingResponse(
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
                List<OfferingAttributeDetailDto> attributeDetails) {
            this(id, providerId, providerName, name, category, description, basePrice, estimatedDurationMinutes, active,
                    priceType, inspectionFee, inspectionFeePolicy, inspectionFeeAuditFlag, inspectionFeeWarning,
                    workmanshipDurationDays, priceVersion, coverageAreas, publicationStatus,
                    shortDescription, includedWork, excludedWork, preparationNotes,
                    thumbnailMediaId, thumbnailUrl, galleryMedia, attributes, attributeDetails,
                    CompatibilityMode.NOT_APPLICABLE, DeviceCompatibilitySpec.empty());
        }

        public ServiceOfferingResponse(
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
                List<OfferingMediaItemDto> galleryMedia) {
            this(id, providerId, providerName, name, category, description, basePrice, estimatedDurationMinutes, active,
                    priceType, inspectionFee, inspectionFeePolicy, inspectionFeeAuditFlag, inspectionFeeWarning,
                    workmanshipDurationDays, priceVersion, coverageAreas, publicationStatus,
                    shortDescription, includedWork, excludedWork, preparationNotes,
                    thumbnailMediaId, thumbnailUrl, galleryMedia, Map.of(), List.of());
        }

        public ServiceOfferingResponse(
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
                List<CoverageAreaItem> coverageAreas) {
            this(id, providerId, providerName, name, category, description, basePrice, estimatedDurationMinutes, active,
                    priceType, inspectionFee, inspectionFeePolicy, inspectionFeeAuditFlag, inspectionFeeWarning,
                    workmanshipDurationDays, priceVersion, coverageAreas,
                    active ? PublicationStatus.PUBLISHED : PublicationStatus.INACTIVE,
                    null, null, null, null, null, null, List.of());
        }

        public ServiceOfferingResponse(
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
                int priceVersion,
                List<CoverageAreaItem> coverageAreas) {
            this(id, providerId, providerName, name, category, description, basePrice, estimatedDurationMinutes, active,
                    priceType, inspectionFee, InspectionFeePolicy.NO_FEE, false, null, 7, priceVersion, coverageAreas);
        }

        public ServiceOfferingResponse(
                UUID id,
                UUID providerId,
                String providerName,
                String name,
                String category,
                String description,
                long basePrice,
                int estimatedDurationMinutes,
                boolean active) {
            this(id, providerId, providerName, name, category, description, basePrice, estimatedDurationMinutes, active,
                    ServicePriceType.FIXED, null, InspectionFeePolicy.NO_FEE, false, null, 7, 1, List.of());
        }
    }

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
            Long version) {}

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
            List<CoverageAreaItem> coverageAreas) {
        public ProviderResponse(
                UUID id,
                String name,
                String description,
                String city,
                String phone,
                double ratingAvg,
                int reviewCount,
                String status) {
            this(id, name, description, city, phone, ratingAvg, reviewCount, status,
                    null, null, null, null, null, null, false, List.of(), List.of());
        }

        public ProviderResponse(
                UUID id,
                String name,
                String description,
                String city,
                String phone,
                double ratingAvg,
                String status) {
            this(id, name, description, city, phone, ratingAvg, 0, status);
        }
    }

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
            boolean isOnline) {
        public TechnicianResponse(
                UUID id,
                String profileId,
                UUID providerId,
                String fullName,
                List<String> specialties,
                int experienceYears,
                double ratingAvg,
                int activeAllocations,
                String status) {
            this(id, profileId, providerId, fullName, specialties, experienceYears, ratingAvg, activeAllocations, status, true);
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
            String source) {
        public ScheduleWindowResponse(
                UUID id,
                UUID technicianId,
                Instant startsAt,
                Instant endsAt,
                String status,
                UUID allocatedBookingId,
                Long version) {
            this(id, technicianId, startsAt, endsAt, status, allocatedBookingId, version, "MANUAL");
        }
    }

    public record CreateScheduleWindowRequest(
            @NotNull Instant startsAt,
            @NotNull Instant endsAt) {
    }

    public record UpdateScheduleWindowRequest(
            Instant startsAt,
            Instant endsAt,
            String status) {
    }
}
