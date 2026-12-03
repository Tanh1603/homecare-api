package com.homecare.provider.service;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.common.web.PageResponse;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.repository.CategoryQualificationRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ServiceCategoryService {

    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Z0-9_]{2,50}$");
    private static final int MAX_WORKMANSHIP_LIMIT = 3650;
    private static final int MAX_DESCRIPTION_LENGTH = 500;
    private static final int MAX_ICON_NAME_LENGTH = 60;
    private static final int MAX_THUMBNAIL_URL_LENGTH = 500;

    private final ServiceCategoryRepository categoryRepository;
    private final ServiceOfferingRepository offeringRepository;
    private final CategoryQualificationRepository qualificationRepository;
    private final ProviderMediaAdapter mediaAdapter;

    public record ServiceCategoryResponse(
            UUID id,
            String code,
            String name,
            String description,
            UUID thumbnailMediaId,
            String thumbnailUrl,
            String iconName,
            int displayOrder,
            boolean active,
            boolean requiresQualification,
            int minWorkmanshipDays,
            int maxWorkmanshipDays,
            int defaultWorkmanshipDays) {

        public static ServiceCategoryResponse from(ServiceCategoryEntity e) {
            return new ServiceCategoryResponse(
                    e.getId(),
                    e.getCode(),
                    e.getName(),
                    e.getDescription(),
                    e.getThumbnailMediaId(),
                    e.getThumbnailUrl(),
                    e.getIconName(),
                    e.getDisplayOrder(),
                    e.isActive(),
                    e.isRequiresQualification(),
                    e.getMinWorkmanshipDays(),
                    e.getMaxWorkmanshipDays(),
                    e.getDefaultWorkmanshipDays());
        }
    }

    public record AdminServiceCategoryResponse(
            UUID id,
            String code,
            String name,
            String description,
            UUID thumbnailMediaId,
            String thumbnailUrl,
            String iconName,
            int displayOrder,
            boolean active,
            boolean requiresQualification,
            int minWorkmanshipDays,
            int maxWorkmanshipDays,
            int defaultWorkmanshipDays,
            long offeringCount,
            long qualificationCount,
            boolean referenced,
            Instant createdAt,
            Instant updatedAt) {

        public static AdminServiceCategoryResponse from(
                ServiceCategoryEntity e, long offeringCount, long qualificationCount) {
            return new AdminServiceCategoryResponse(
                    e.getId(),
                    e.getCode(),
                    e.getName(),
                    e.getDescription(),
                    e.getThumbnailMediaId(),
                    e.getThumbnailUrl(),
                    e.getIconName(),
                    e.getDisplayOrder(),
                    e.isActive(),
                    e.isRequiresQualification(),
                    e.getMinWorkmanshipDays(),
                    e.getMaxWorkmanshipDays(),
                    e.getDefaultWorkmanshipDays(),
                    offeringCount,
                    qualificationCount,
                    offeringCount + qualificationCount > 0,
                    e.getCreatedAt(),
                    e.getUpdatedAt());
        }
    }

    public record CreateServiceCategoryRequest(
            String code,
            String name,
            String description,
            UUID thumbnailMediaId,
            String thumbnailUrl,
            String iconName,
            Integer displayOrder,
            Boolean active,
            Boolean requiresQualification,
            Integer minWorkmanshipDays,
            Integer maxWorkmanshipDays,
            Integer defaultWorkmanshipDays) {}

    public record UpdateServiceCategoryRequest(
            String code,
            String name,
            String description,
            UUID thumbnailMediaId,
            String thumbnailUrl,
            String iconName,
            Integer displayOrder,
            Boolean requiresQualification,
            Integer minWorkmanshipDays,
            Integer maxWorkmanshipDays,
            Integer defaultWorkmanshipDays,
            Boolean clearThumbnail) {}

    @Transactional(readOnly = true)
    public List<ServiceCategoryResponse> listActiveCategories() {
        return categoryRepository.findByActiveTrueOrderByDisplayOrderAscNameAsc().stream()
                .map(ServiceCategoryResponse::from)
                .toList();
    }

    @Transactional(readOnly = true)
    public ServiceCategoryResponse getActiveCategoryByCode(String rawCode) {
        String code = ServiceCategoryEntity.normalizeCode(rawCode);
        ServiceCategoryEntity entity = categoryRepository.findByCodeIgnoreCase(code)
                .filter(ServiceCategoryEntity::isActive)
                .orElseThrow(() -> new DomainException(
                        CommonErrorCode.RESOURCE_NOT_FOUND, "Service category not found: " + rawCode));
        return ServiceCategoryResponse.from(entity);
    }

    @Transactional(readOnly = true)
    public PageResponse<AdminServiceCategoryResponse> listAdminCategories(
            String q, Boolean active, int page, int size) {
        PageResponse.validate(page, size);
        String query = trimToNull(q);
        Page<ServiceCategoryEntity> result = categoryRepository.searchAdmin(
                query, active, PageRequest.of(page - 1, size));
        List<ServiceCategoryEntity> content = result.getContent();
        List<String> codes = content.stream()
                .map(e -> e.getCode().toUpperCase(Locale.ROOT))
                .distinct()
                .toList();
        Map<String, Long> offeringCounts = codes.isEmpty()
                ? Map.of()
                : toCountMap(offeringRepository.countByCategoryCodes(codes));
        Map<String, Long> qualificationCounts = codes.isEmpty()
                ? Map.of()
                : toCountMap(qualificationRepository.countByCategoryCodes(codes));
        List<AdminServiceCategoryResponse> items = content.stream()
                .map(e -> AdminServiceCategoryResponse.from(
                        e,
                        offeringCounts.getOrDefault(e.getCode().toUpperCase(Locale.ROOT), 0L),
                        qualificationCounts.getOrDefault(e.getCode().toUpperCase(Locale.ROOT), 0L)))
                .toList();
        return PageResponse.of(items, page, size, result.getTotalElements());
    }

    @Transactional
    public AdminServiceCategoryResponse createCategory(CreateServiceCategoryRequest req, String adminUserId) {
        if (req == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Request body is required.");
        }
        String code = validateCanonicalCode(req.code());
        if (categoryRepository.existsByCodeIgnoreCase(code)) {
            throw new DomainException(CommonErrorCode.CONFLICT, "Service category code already exists: " + code);
        }
        String name = validateName(req.name());
        String description = validateMaxLength(req.description(), MAX_DESCRIPTION_LENGTH, "description");
        String iconName = validateMaxLength(req.iconName(), MAX_ICON_NAME_LENGTH, "iconName");
        String thumbnailUrl = validateMaxLength(req.thumbnailUrl(), MAX_THUMBNAIL_URL_LENGTH, "thumbnailUrl");
        if (thumbnailUrl != null && req.thumbnailMediaId() == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "thumbnailUrl requires thumbnailMediaId.");
        }
        int minDays = req.minWorkmanshipDays() != null ? req.minWorkmanshipDays() : 7;
        int maxDays = req.maxWorkmanshipDays() != null ? req.maxWorkmanshipDays() : 90;
        int defaultDays = req.defaultWorkmanshipDays() != null
                ? req.defaultWorkmanshipDays()
                : Math.max(minDays, Math.min(30, maxDays));
        validateWorkmanshipBounds(minDays, maxDays, defaultDays);

        Instant now = Instant.now();
        UUID id = UUID.randomUUID();
        ServiceCategoryEntity entity = ServiceCategoryEntity.builder()
                .id(id)
                .code(code)
                .name(name)
                .description(description)
                .thumbnailMediaId(req.thumbnailMediaId())
                .thumbnailUrl(thumbnailUrl)
                .iconName(iconName)
                .displayOrder(req.displayOrder() != null ? req.displayOrder() : 0)
                .active(req.active() == null || req.active())
                .requiresQualification(Boolean.TRUE.equals(req.requiresQualification()))
                .minWorkmanshipDays(minDays)
                .maxWorkmanshipDays(maxDays)
                .defaultWorkmanshipDays(defaultDays)
                .createdAt(now)
                .updatedAt(now)
                .createdBy(adminUserId)
                .updatedBy(adminUserId)
                .build();

        ServiceCategoryEntity saved = categoryRepository.save(entity);
        if (saved.getThumbnailMediaId() != null) {
            List<String> urls = mediaAdapter.reserveMediaIdsAndEnqueueAttached(
                    adminUserId, null, MediaPurpose.PUBLIC_IMAGE,
                    "SERVICE_CATEGORY", saved.getId(), List.of(saved.getThumbnailMediaId()), List.of(), now);
            if (!urls.isEmpty()) {
                saved.setThumbnailUrl(urls.getFirst());
                saved = categoryRepository.save(saved);
            }
        }
        return toAdminResponse(saved);
    }

    @Transactional
    public AdminServiceCategoryResponse updateCategory(UUID id, UpdateServiceCategoryRequest req, String adminUserId) {
        if (req == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Request body is required.");
        }
        ServiceCategoryEntity existing = categoryRepository.findById(id)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Service category not found."));

        if (req.code() != null && !req.code().isBlank()) {
            String normalizedIncoming = ServiceCategoryEntity.normalizeCode(req.code());
            if (!existing.getCode().equals(normalizedIncoming)) {
                throw new DomainException(CommonErrorCode.CONFLICT, "Service category code is immutable once created.");
            }
        }
        if (req.name() != null) {
            existing.setName(validateName(req.name()));
        }
        if (req.description() != null) {
            existing.setDescription(validateMaxLength(req.description(), MAX_DESCRIPTION_LENGTH, "description"));
        }
        if (req.iconName() != null) {
            existing.setIconName(validateMaxLength(req.iconName(), MAX_ICON_NAME_LENGTH, "iconName"));
        }
        if (req.displayOrder() != null) {
            existing.setDisplayOrder(req.displayOrder());
        }
        if (req.requiresQualification() != null) {
            existing.setRequiresQualification(req.requiresQualification());
        }
        int minDays = req.minWorkmanshipDays() != null ? req.minWorkmanshipDays() : existing.getMinWorkmanshipDays();
        int maxDays = req.maxWorkmanshipDays() != null ? req.maxWorkmanshipDays() : existing.getMaxWorkmanshipDays();
        int defaultDays = req.defaultWorkmanshipDays() != null ? req.defaultWorkmanshipDays() : existing.getDefaultWorkmanshipDays();
        validateWorkmanshipBounds(minDays, maxDays, defaultDays);
        existing.setMinWorkmanshipDays(minDays);
        existing.setMaxWorkmanshipDays(maxDays);
        existing.setDefaultWorkmanshipDays(defaultDays);

        Instant now = Instant.now();
        UUID previousMediaId = existing.getThumbnailMediaId();
        boolean clearThumbnail = Boolean.TRUE.equals(req.clearThumbnail());
        boolean attachNewThumbnail = !clearThumbnail
                && req.thumbnailMediaId() != null
                && !req.thumbnailMediaId().equals(previousMediaId);

        if (clearThumbnail) {
            existing.setThumbnailMediaId(null);
            existing.setThumbnailUrl(null);
        } else {
            if (req.thumbnailMediaId() != null) {
                existing.setThumbnailMediaId(req.thumbnailMediaId());
            }
            if (req.thumbnailUrl() != null) {
                String validatedUrl = validateMaxLength(req.thumbnailUrl(), MAX_THUMBNAIL_URL_LENGTH, "thumbnailUrl");
                if (validatedUrl != null && existing.getThumbnailMediaId() == null) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "thumbnailUrl requires thumbnailMediaId.");
                }
                existing.setThumbnailUrl(validatedUrl);
            }
        }

        existing.setUpdatedAt(now);
        existing.setUpdatedBy(adminUserId);
        ServiceCategoryEntity saved = categoryRepository.save(existing);

        if (clearThumbnail && previousMediaId != null) {
            mediaAdapter.enqueueDetached("SERVICE_CATEGORY", saved.getId(), List.of(previousMediaId), now);
        } else if (attachNewThumbnail) {
            List<UUID> replaced = previousMediaId != null ? List.of(previousMediaId) : List.of();
            List<String> urls = mediaAdapter.reserveMediaIdsAndEnqueueAttached(
                    adminUserId, null, MediaPurpose.PUBLIC_IMAGE,
                    "SERVICE_CATEGORY", saved.getId(), List.of(saved.getThumbnailMediaId()), replaced, now);
            if (!urls.isEmpty()) {
                saved.setThumbnailUrl(urls.getFirst());
                saved = categoryRepository.save(saved);
            }
        }
        return toAdminResponse(saved);
    }

    @Transactional
    public AdminServiceCategoryResponse updateCategoryStatus(UUID id, boolean active, String adminUserId) {
        ServiceCategoryEntity existing = categoryRepository.findById(id)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Service category not found."));
        existing.setActive(active);
        existing.setUpdatedAt(Instant.now());
        existing.setUpdatedBy(adminUserId);
        return toAdminResponse(categoryRepository.save(existing));
    }

    @Transactional(readOnly = true)
    public Optional<ServiceCategoryEntity> findByCode(String rawCode) {
        if (rawCode == null || rawCode.isBlank()) {
            return Optional.empty();
        }
        return categoryRepository.findByCodeIgnoreCase(ServiceCategoryEntity.normalizeCode(rawCode));
    }

    @Transactional(readOnly = true)
    public ServiceCategoryEntity requireCategory(String rawCode) {
        return findByCode(rawCode)
                .orElseThrow(() -> new DomainException(
                        CommonErrorCode.VALIDATION_FAILED,
                        "Unknown ServiceCategory: " + rawCode));
    }

    @Transactional(readOnly = true)
    public ServiceCategoryEntity requireActiveCategory(String rawCode) {
        ServiceCategoryEntity category = requireCategory(rawCode);
        if (!category.isActive()) {
            throw new DomainException(
                    CommonErrorCode.CONFLICT,
                    "ServiceCategory is inactive: " + category.getCode());
        }
        return category;
    }

    private AdminServiceCategoryResponse toAdminResponse(ServiceCategoryEntity e) {
        long offerings = offeringRepository.countByCategoryIgnoreCase(e.getCode());
        long qualifications = qualificationRepository.countByCategoryIgnoreCase(e.getCode());
        return AdminServiceCategoryResponse.from(e, offerings, qualifications);
    }

    private static String validateCanonicalCode(String rawCode) {
        String code = ServiceCategoryEntity.normalizeCode(rawCode);
        if (!CODE_PATTERN.matcher(code).matches()) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Category code must match ^[A-Z0-9_]{2,50}$");
        }
        return code;
    }

    private static String validateName(String rawName) {
        String trimmed = rawName == null ? "" : rawName.trim();
        if (trimmed.isEmpty() || trimmed.length() > 120) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Category name must be between 1 and 120 characters.");
        }
        return trimmed;
    }

    private static void validateWorkmanshipBounds(int minDays, int maxDays, int defaultDays) {
        if (minDays < 0 || maxDays < minDays || maxDays > MAX_WORKMANSHIP_LIMIT) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Invalid workmanship day range [" + minDays + ", " + maxDays + "].");
        }
        if (defaultDays < minDays || defaultDays > maxDays) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "defaultWorkmanshipDays must be within [" + minDays + ", " + maxDays + "].");
        }
    }

    private static Map<String, Long> toCountMap(List<Object[]> rows) {
        Map<String, Long> counts = new HashMap<>();
        if (rows == null) {
            return counts;
        }
        for (Object[] row : rows) {
            if (row != null && row.length >= 2 && row[0] != null && row[1] instanceof Number num) {
                counts.put(row[0].toString().toUpperCase(Locale.ROOT), num.longValue());
            }
        }
        return counts;
    }

    private static String validateMaxLength(String value, int maxLength, String fieldName) {
        String trimmed = trimToNull(value);
        if (trimmed != null && trimmed.length() > maxLength) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    fieldName + " must not exceed " + maxLength + " characters.");
        }
        return trimmed;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
