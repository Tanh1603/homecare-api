package com.homecare.provider.service;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.common.web.PageResponse;
import com.homecare.provider.entity.CategoryRequirementEntity;
import com.homecare.provider.entity.CategoryRiskLevel;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.CredentialTypeEntity;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.repository.CategoryRequirementRepository;
import com.homecare.provider.repository.CredentialTypeRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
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
    private static final String TECH_SCOPE_PUBLISH_ERROR =
            "Chưa thể kích hoạt danh mục có hồ sơ bắt buộc dành cho Kỹ thuật viên trong MVP-03.1 (tính năng thuộc MVP-03.3). Vui lòng để danh mục ở trạng thái Tạm ngưng hoặc chuyển sang phạm vi Doanh nghiệp.";

    private final ServiceCategoryRepository categoryRepository;
    private final ServiceOfferingRepository offeringRepository;
    private final CategoryRequirementRepository requirementRepository;
    private final CredentialTypeRepository credentialTypeRepository;
    private final ProviderMediaAdapter mediaAdapter;
    private final OfferingEligibilityReconciliationService reconciliationService;
    private final EntityManager entityManager;
    private final Clock clock;

    public record CategoryRequirementInput(
            UUID credentialTypeId,
            CredentialTargetScope targetScope,
            Boolean required,
            Boolean requiresExpiry,
            Integer displayOrder) {}

    public record CategoryRequirementResponse(
            UUID id,
            UUID credentialTypeId,
            String credentialTypeCode,
            String credentialTypeName,
            CredentialTargetScope targetScope,
            boolean required,
            boolean requiresExpiry,
            int displayOrder) {

        public static CategoryRequirementResponse from(CategoryRequirementEntity e) {
            return new CategoryRequirementResponse(
                    e.getId(),
                    e.getCredentialType().getId(),
                    e.getCredentialType().getCode(),
                    e.getCredentialType().getName(),
                    e.getTargetScope(),
                    e.isRequired(),
                    e.isRequiresExpiry(),
                    e.getDisplayOrder());
        }
    }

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
            CategoryRiskLevel riskLevel,
            int minWorkmanshipDays,
            int maxWorkmanshipDays,
            int defaultWorkmanshipDays,
            int policyVersion,
            List<CategoryRequirementResponse> requirements) {

        public static ServiceCategoryResponse from(
                ServiceCategoryEntity e, List<CategoryRequirementResponse> requirements) {
            List<CategoryRequirementResponse> safeReqs = requirements != null ? requirements : List.of();
            boolean requiresQual = safeReqs.stream().anyMatch(CategoryRequirementResponse::required);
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
                    requiresQual,
                    e.getRiskLevel() != null ? e.getRiskLevel() : CategoryRiskLevel.LOW,
                    e.getMinWorkmanshipDays(),
                    e.getMaxWorkmanshipDays(),
                    e.getDefaultWorkmanshipDays(),
                    Math.max(1, e.getPolicyVersion()),
                    safeReqs);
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
            CategoryRiskLevel riskLevel,
            int minWorkmanshipDays,
            int maxWorkmanshipDays,
            int defaultWorkmanshipDays,
            long offeringCount,
            long qualificationCount,
            boolean referenced,
            int policyVersion,
            Long version,
            List<CategoryRequirementResponse> requirements,
            Instant createdAt,
            Instant updatedAt) {

        public static AdminServiceCategoryResponse from(
                ServiceCategoryEntity e,
                long offeringCount,
                List<CategoryRequirementResponse> requirements) {
            List<CategoryRequirementResponse> safeReqs = requirements != null ? requirements : List.of();
            boolean requiresQual = safeReqs.stream().anyMatch(CategoryRequirementResponse::required);
            long reqCount = safeReqs.size();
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
                    requiresQual,
                    e.getRiskLevel() != null ? e.getRiskLevel() : CategoryRiskLevel.LOW,
                    e.getMinWorkmanshipDays(),
                    e.getMaxWorkmanshipDays(),
                    e.getDefaultWorkmanshipDays(),
                    offeringCount,
                    reqCount,
                    offeringCount + reqCount > 0,
                    Math.max(1, e.getPolicyVersion()),
                    e.getVersion(),
                    safeReqs,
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
            Integer defaultWorkmanshipDays,
            CategoryRiskLevel riskLevel,
            List<CategoryRequirementInput> requirements) {}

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
            Boolean clearThumbnail,
            CategoryRiskLevel riskLevel,
            List<CategoryRequirementInput> requirements,
            Long version) {
        public UpdateServiceCategoryRequest(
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
                Boolean clearThumbnail,
                CategoryRiskLevel riskLevel,
                List<CategoryRequirementInput> requirements) {
            this(code, name, description, thumbnailMediaId, thumbnailUrl, iconName, displayOrder,
                    requiresQualification, minWorkmanshipDays, maxWorkmanshipDays, defaultWorkmanshipDays,
                    clearThumbnail, riskLevel, requirements, null);
        }
    }

    @Transactional(readOnly = true)
    public List<ServiceCategoryResponse> listActiveCategories() {
        List<ServiceCategoryEntity> active = categoryRepository.findByActiveTrueOrderByDisplayOrderAscNameAsc();
        Map<UUID, List<CategoryRequirementResponse>> reqsByCat = loadRequirementsByCategory(active);
        return active.stream()
                .map(c -> ServiceCategoryResponse.from(c, reqsByCat.getOrDefault(c.getId(), List.of())))
                .toList();
    }

    @Transactional(readOnly = true)
    public ServiceCategoryResponse getActiveCategoryByCode(String rawCode) {
        String code = ServiceCategoryEntity.normalizeCode(rawCode);
        ServiceCategoryEntity entity = categoryRepository.findByCodeIgnoreCase(code)
                .filter(ServiceCategoryEntity::isActive)
                .orElseThrow(() -> new DomainException(
                        CommonErrorCode.RESOURCE_NOT_FOUND, "Service category not found: " + rawCode));
        List<CategoryRequirementResponse> reqs = requirementRepository
                .findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(entity.getId()).stream()
                .map(CategoryRequirementResponse::from)
                .toList();
        return ServiceCategoryResponse.from(entity, reqs);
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
        Map<UUID, List<CategoryRequirementResponse>> reqsByCat = loadRequirementsByCategory(content);
        List<AdminServiceCategoryResponse> items = content.stream()
                .map(e -> AdminServiceCategoryResponse.from(
                        e,
                        offeringCounts.getOrDefault(e.getCode().toUpperCase(Locale.ROOT), 0L),
                        reqsByCat.getOrDefault(e.getId(), List.of())))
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

        boolean active = req.active() == null || req.active();
        Instant now = clock.instant();
        UUID id = UUID.randomUUID();
        List<CategoryRequirementEntity> preparedReqs = req.requirements() != null
                ? buildAndValidateRequirements(id, req.requirements(), active, now)
                : List.of();
        boolean requiresQual = preparedReqs.stream().anyMatch(CategoryRequirementEntity::isRequired);
        if (req.requiresQualification() != null && req.requiresQualification() != requiresQual) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "requiresQualification được suy diễn tự động từ category_requirements và không thể đặt mâu thuẫn.");
        }
        CategoryRiskLevel riskLevel = req.riskLevel() != null
                ? req.riskLevel()
                : (requiresQual ? CategoryRiskLevel.HIGH : CategoryRiskLevel.LOW);

        ServiceCategoryEntity entity = ServiceCategoryEntity.builder()
                .id(id)
                .code(code)
                .name(name)
                .description(description)
                .thumbnailMediaId(req.thumbnailMediaId())
                .thumbnailUrl(thumbnailUrl)
                .iconName(iconName)
                .displayOrder(req.displayOrder() != null ? req.displayOrder() : 0)
                .active(active)
                .requiresQualification(requiresQual)
                .riskLevel(riskLevel)
                .minWorkmanshipDays(minDays)
                .maxWorkmanshipDays(maxDays)
                .defaultWorkmanshipDays(defaultDays)
                .createdAt(now)
                .updatedAt(now)
                .createdBy(adminUserId)
                .updatedBy(adminUserId)
                .build();

        ServiceCategoryEntity saved = categoryRepository.save(entity);
        List<CategoryRequirementEntity> savedReqs = List.of();
        if (!preparedReqs.isEmpty()) {
            savedReqs = requirementRepository.saveAll(preparedReqs);
        }
        if (saved.getThumbnailMediaId() != null) {
            List<String> urls = mediaAdapter.reserveMediaIdsAndEnqueueAttached(
                    adminUserId, null, MediaPurpose.PUBLIC_IMAGE,
                    "SERVICE_CATEGORY", saved.getId(), List.of(saved.getThumbnailMediaId()), List.of(), now);
            if (!urls.isEmpty()) {
                saved.setThumbnailUrl(urls.getFirst());
                saved = categoryRepository.save(saved);
            }
        }
        return toAdminResponse(saved, savedReqs.stream().map(CategoryRequirementResponse::from).toList());
    }

    @Transactional
    public AdminServiceCategoryResponse updateCategory(UUID id, UpdateServiceCategoryRequest req, String adminUserId) {
        if (req == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Request body is required.");
        }
        ServiceCategoryEntity existing = categoryRepository.findById(id)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Service category not found."));
        if (req.version() != null && existing.getVersion() != null && !req.version().equals(existing.getVersion())) {
            throw new ObjectOptimisticLockingFailureException(ServiceCategoryEntity.class, id);
        }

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
        if (req.riskLevel() != null) {
            existing.setRiskLevel(req.riskLevel());
        }

        Instant now = clock.instant();
        List<CategoryRequirementEntity> previousReqs = requirementRepository
                .findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(existing.getId());
        boolean previousRequiresQual = existing.isRequiresQualification();
        List<CategoryRequirementEntity> finalReqs;
        if (req.requirements() != null) {
            List<CategoryRequirementEntity> nextReqs = buildAndValidateRequirements(
                    existing.getId(), req.requirements(), existing.isActive(), now);
            entityManager.lock(existing, LockModeType.OPTIMISTIC_FORCE_INCREMENT);
            requirementRepository.deleteByCategoryId(existing.getId());
            requirementRepository.flush();
            finalReqs = nextReqs.isEmpty() ? List.of() : requirementRepository.saveAll(nextReqs);
        } else {
            finalReqs = previousReqs;
        }
        boolean derivedRequiresQual = finalReqs.stream().anyMatch(CategoryRequirementEntity::isRequired);
        if (req.requiresQualification() != null && req.requiresQualification() != derivedRequiresQual) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "requiresQualification được suy diễn tự động từ category_requirements và không thể cập nhật độc lập.");
        }
        existing.setRequiresQualification(derivedRequiresQual);
        boolean policyChanged = previousRequiresQual != derivedRequiresQual
                || !toPolicySignature(previousReqs).equals(toPolicySignature(finalReqs));
        if (policyChanged) {
            existing.setPolicyVersion(Math.max(1, existing.getPolicyVersion()) + 1);
        }

        int minDays = req.minWorkmanshipDays() != null ? req.minWorkmanshipDays() : existing.getMinWorkmanshipDays();
        int maxDays = req.maxWorkmanshipDays() != null ? req.maxWorkmanshipDays() : existing.getMaxWorkmanshipDays();
        int defaultDays = req.defaultWorkmanshipDays() != null ? req.defaultWorkmanshipDays() : existing.getDefaultWorkmanshipDays();
        validateWorkmanshipBounds(minDays, maxDays, defaultDays);
        existing.setMinWorkmanshipDays(minDays);
        existing.setMaxWorkmanshipDays(maxDays);
        existing.setDefaultWorkmanshipDays(defaultDays);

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
        ServiceCategoryEntity saved = categoryRepository.saveAndFlush(existing);

        if (clearThumbnail && previousMediaId != null) {
            mediaAdapter.enqueueDetached("SERVICE_CATEGORY", saved.getId(), List.of(previousMediaId), now);
        } else if (attachNewThumbnail) {
            List<UUID> replaced = previousMediaId != null ? List.of(previousMediaId) : List.of();
            List<String> urls = mediaAdapter.reserveMediaIdsAndEnqueueAttached(
                    adminUserId, null, MediaPurpose.PUBLIC_IMAGE,
                    "SERVICE_CATEGORY", saved.getId(), List.of(saved.getThumbnailMediaId()), replaced, now);
            if (!urls.isEmpty()) {
                saved.setThumbnailUrl(urls.getFirst());
                saved = categoryRepository.saveAndFlush(saved);
            }
        }
        if (policyChanged && saved.isActive()) {
            reconciliationService.reconcileCategoryOfferings(
                    saved.getCode(), "CATEGORY_POLICY_UPDATED", saved.getPolicyVersion(), now);
        }
        return toAdminResponse(saved, finalReqs.stream().map(CategoryRequirementResponse::from).toList());
    }

    @Transactional
    public AdminServiceCategoryResponse updateCategoryStatus(
            UUID id, boolean active, Long expectedVersion, String adminUserId) {
        ServiceCategoryEntity existing = categoryRepository.findById(id)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Service category not found."));
        if (expectedVersion != null && existing.getVersion() != null && !expectedVersion.equals(existing.getVersion())) {
            throw new ObjectOptimisticLockingFailureException(ServiceCategoryEntity.class, id);
        }
        if (active && requirementRepository.existsByCategoryIdAndTargetScopeAndRequiredTrue(
                existing.getId(), CredentialTargetScope.TECHNICIAN)) {
            throw new DomainException(CommonErrorCode.CONFLICT, TECH_SCOPE_PUBLISH_ERROR);
        }
        Instant now = clock.instant();
        existing.setActive(active);
        existing.setUpdatedAt(now);
        existing.setUpdatedBy(adminUserId);
        ServiceCategoryEntity saved = categoryRepository.saveAndFlush(existing);
        List<CategoryRequirementResponse> reqs = requirementRepository
                .findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(saved.getId()).stream()
                .map(CategoryRequirementResponse::from)
                .toList();
        if (saved.isActive() && saved.isRequiresQualification()) {
            reconciliationService.reconcileCategoryOfferings(
                    saved.getCode(), "CATEGORY_POLICY_UPDATED", saved.getPolicyVersion(), now);
        }
        return toAdminResponse(saved, reqs);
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

    private List<CategoryRequirementEntity> buildAndValidateRequirements(
            UUID categoryId,
            List<CategoryRequirementInput> inputs,
            boolean targetActive,
            Instant now) {
        if (inputs.isEmpty()) {
            return List.of();
        }
        Set<UUID> typeIds = new HashSet<>();
        for (CategoryRequirementInput input : inputs) {
            if (input == null || input.credentialTypeId() == null) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "credentialTypeId is required.");
            }
            typeIds.add(input.credentialTypeId());
        }
        Map<UUID, CredentialTypeEntity> typesById = credentialTypeRepository.findAllById(typeIds).stream()
                .collect(Collectors.toMap(CredentialTypeEntity::getId, t -> t));

        Set<String> dedupKeys = new HashSet<>();
        List<CategoryRequirementEntity> built = new ArrayList<>(inputs.size());
        int idx = 1;
        for (CategoryRequirementInput input : inputs) {
            CredentialTypeEntity type = typesById.get(input.credentialTypeId());
            if (type == null || !type.isActive()) {
                throw new DomainException(
                        CommonErrorCode.VALIDATION_FAILED,
                        "CredentialType not found or inactive: " + input.credentialTypeId());
            }
            CredentialTargetScope scope = input.targetScope() != null
                    ? input.targetScope()
                    : type.getDefaultTargetScope();
            boolean required = input.required() == null || input.required();
            boolean requiresExpiry = input.requiresExpiry() != null
                    ? input.requiresExpiry()
                    : type.isDefaultRequiresExpiry();
            if (targetActive && scope == CredentialTargetScope.TECHNICIAN && required) {
                throw new DomainException(CommonErrorCode.CONFLICT, TECH_SCOPE_PUBLISH_ERROR);
            }
            String key = type.getId() + ":" + scope.name();
            if (!dedupKeys.add(key)) {
                throw new DomainException(
                        CommonErrorCode.CONFLICT,
                        "Duplicate requirement for " + type.getCode() + " in scope " + scope.name());
            }
            built.add(CategoryRequirementEntity.builder()
                    .id(UUID.randomUUID())
                    .categoryId(categoryId)
                    .credentialType(type)
                    .targetScope(scope)
                    .required(required)
                    .requiresExpiry(requiresExpiry)
                    .displayOrder(input.displayOrder() != null ? input.displayOrder() : idx)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
            idx++;
        }
        return built;
    }

    private Map<UUID, List<CategoryRequirementResponse>> loadRequirementsByCategory(
            List<ServiceCategoryEntity> categories) {
        if (categories == null || categories.isEmpty()) {
            return Map.of();
        }
        List<UUID> ids = categories.stream().map(ServiceCategoryEntity::getId).toList();
        return requirementRepository.findByCategoryIdInOrderByDisplayOrderAscCreatedAtAsc(ids).stream()
                .collect(Collectors.groupingBy(
                        CategoryRequirementEntity::getCategoryId,
                        Collectors.mapping(CategoryRequirementResponse::from, Collectors.toList())));
    }

    private static Set<String> toPolicySignature(List<CategoryRequirementEntity> reqs) {
        if (reqs == null || reqs.isEmpty()) {
            return Set.of();
        }
        return reqs.stream()
                .map(r -> r.getCredentialType().getId()
                        + ":" + r.getTargetScope().name()
                        + ":" + r.isRequired()
                        + ":" + r.isRequiresExpiry())
                .collect(Collectors.toSet());
    }

    private AdminServiceCategoryResponse toAdminResponse(
            ServiceCategoryEntity e, List<CategoryRequirementResponse> requirements) {
        long offerings = offeringRepository.countByCategoryIgnoreCase(e.getCode());
        return AdminServiceCategoryResponse.from(e, offerings, requirements);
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
