package com.homecare.provider.service;

import com.homecare.common.error.DomainException;
import com.homecare.provider.entity.CategoryRequirementEntity;
import com.homecare.provider.entity.CategoryRiskLevel;
import com.homecare.provider.entity.CredentialDocumentEntity;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.EffectiveRequirementStatus;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.exception.ProviderErrorCode;
import com.homecare.provider.repository.CategoryRequirementRepository;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class QualificationEligibilityService {

    public record ProviderCategoryKey(UUID providerId, String categoryCode) {}

    public record CredentialDocumentSummary(
            UUID id,
            UUID mediaId,
            String objectKey,
            String bucket,
            String fileName,
            String contentType,
            Long fileSize) {
        public static CredentialDocumentSummary from(CredentialDocumentEntity e) {
            return new CredentialDocumentSummary(
                    e.getId(), e.getMediaId(), e.getObjectKey(), e.getBucket(),
                    e.getFileName(), e.getContentType(), e.getFileSize());
        }
    }

    public record RequirementEligibilityItem(
            UUID requirementId,
            UUID credentialTypeId,
            String credentialTypeCode,
            String credentialTypeName,
            CredentialTargetScope targetScope,
            boolean required,
            boolean requiresExpiry,
            EffectiveRequirementStatus effectiveStatus,
            boolean satisfied,
            String statusReason,
            UUID credentialId,
            CredentialStatus credentialStatus,
            Instant expiresAt,
            String rejectionReason,
            List<CredentialDocumentSummary> documents) {}

    public record CategoryEligibilityResponse(
            UUID categoryId,
            String categoryCode,
            String categoryName,
            CategoryRiskLevel riskLevel,
            boolean active,
            boolean requiresQualification,
            boolean eligible,
            String blockingReason,
            int policyVersion,
            List<RequirementEligibilityItem> requirements) {}

    private final ServiceCategoryRepository categoryRepository;
    private final CategoryRequirementRepository requirementRepository;
    private final CredentialRepository credentialRepository;
    private final CredentialDocumentRepository documentRepository;
    private final ProviderRepository providerRepository;
    private final Clock clock;

    @Transactional(readOnly = true)
    public boolean isEligible(UUID providerOrOrgId, String categoryCode) {
        return isEligibleAt(providerOrOrgId, categoryCode, clock.instant());
    }

    @Transactional(readOnly = true)
    public boolean isEligibleAt(UUID providerOrOrgId, String categoryCode, Instant now) {
        if (providerOrOrgId == null || categoryCode == null || categoryCode.isBlank()) {
            return false;
        }
        String code = ServiceCategoryEntity.normalizeCode(categoryCode);
        Optional<ServiceCategoryEntity> categoryOpt = categoryRepository.findByCodeIgnoreCase(code);
        Instant effectiveNow = now != null ? now : clock.instant();
        return categoryOpt.map(cat -> evaluateCategory(providerOrOrgId, cat, effectiveNow).eligible()).orElse(false);
    }

    @Transactional(readOnly = true)
    public Map<ProviderCategoryKey, Boolean> batchEvaluateEligibility(
            Collection<ProviderCategoryKey> pairs, Instant now) {
        if (pairs == null || pairs.isEmpty()) {
            return Map.of();
        }
        Instant effectiveNow = now != null ? now : clock.instant();
        Set<ProviderCategoryKey> distinctPairs = pairs.stream()
                .filter(p -> p != null && p.providerId() != null && p.categoryCode() != null && !p.categoryCode().isBlank())
                .map(p -> new ProviderCategoryKey(p.providerId(), ServiceCategoryEntity.normalizeCode(p.categoryCode())))
                .collect(Collectors.toSet());
        if (distinctPairs.isEmpty()) {
            return Map.of();
        }

        Set<String> categoryCodes = distinctPairs.stream()
                .map(ProviderCategoryKey::categoryCode)
                .collect(Collectors.toSet());
        Map<String, ServiceCategoryEntity> categoriesByCode = categoryRepository.findByCodeIn(categoryCodes).stream()
                .collect(Collectors.toMap(
                        c -> ServiceCategoryEntity.normalizeCode(c.getCode()),
                        c -> c,
                        (a, b) -> a));

        List<UUID> catIds = categoriesByCode.values().stream()
                .map(ServiceCategoryEntity::getId)
                .toList();
        Map<UUID, List<CategoryRequirementEntity>> reqsByCat = catIds.isEmpty()
                ? Map.of()
                : requirementRepository.findByCategoryIdInOrderByDisplayOrderAscCreatedAtAsc(catIds).stream()
                        .collect(Collectors.groupingBy(CategoryRequirementEntity::getCategoryId));

        Set<UUID> inputIds = distinctPairs.stream()
                .map(ProviderCategoryKey::providerId)
                .collect(Collectors.toSet());
        Map<UUID, UUID> ownerIdByInput = resolveCanonicalOwnerIds(inputIds);
        Set<UUID> ownerIds = Set.copyOf(ownerIdByInput.values());

        Map<UUID, Map<UUID, CredentialEntity>> credsByOwnerAndType = loadOrgCredentialsByOwner(ownerIds);
        List<CredentialEntity> allCreds = credsByOwnerAndType.values().stream()
                .flatMap(m -> m.values().stream())
                .toList();
        Map<UUID, List<CredentialDocumentSummary>> docsByCred = loadDocsByCredential(allCreds);

        Map<ProviderCategoryKey, Boolean> results = new HashMap<>(distinctPairs.size());
        for (ProviderCategoryKey pair : distinctPairs) {
            ServiceCategoryEntity category = categoriesByCode.get(pair.categoryCode());
            if (category == null) {
                results.put(pair, false);
                continue;
            }
            UUID ownerId = ownerIdByInput.getOrDefault(pair.providerId(), pair.providerId());
            Map<UUID, CredentialEntity> credsByType = credsByOwnerAndType.getOrDefault(ownerId, Map.of());
            List<CategoryRequirementEntity> reqs = reqsByCat.getOrDefault(category.getId(), List.of());
            boolean eligible = evaluateCategoryWithPreloaded(category, reqs, credsByType, docsByCred, effectiveNow)
                    .eligible();
            results.put(pair, eligible);
        }
        return results;
    }

    @Transactional(readOnly = true)
    public void assertEligible(UUID providerOrOrgId, String categoryCode) {
        String code = ServiceCategoryEntity.normalizeCode(categoryCode);
        ServiceCategoryEntity category = categoryRepository.findByCodeIgnoreCase(code)
                .orElseThrow(() -> new DomainException(
                        ProviderErrorCode.ORGANIZATION_NOT_APPROVED,
                        "Unknown service category: " + categoryCode));
        CategoryEligibilityResponse evaluation = evaluateCategory(providerOrOrgId, category);
        if (!evaluation.eligible()) {
            throw new DomainException(
                    ProviderErrorCode.ORGANIZATION_NOT_APPROVED,
                    evaluation.blockingReason() != null
                            ? evaluation.blockingReason()
                            : "Admin Qualification Verification is required before activating " + category.getCode() + " offerings.");
        }
    }

    @Transactional(readOnly = true)
    public CategoryEligibilityResponse evaluateCategory(UUID providerOrOrgId, ServiceCategoryEntity category) {
        return evaluateCategory(providerOrOrgId, category, clock.instant());
    }

    private CategoryEligibilityResponse evaluateCategory(
            UUID providerOrOrgId, ServiceCategoryEntity category, Instant now) {
        UUID ownerId = resolveCanonicalOwnerId(providerOrOrgId);
        List<CategoryRequirementEntity> reqs = requirementRepository
                .findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(category.getId());
        if (reqs.isEmpty()) {
            boolean eligible = !category.isRequiresQualification();
            String reason = eligible
                    ? null
                    : "Danh mục " + category.getCode() + " chưa cấu hình hồ sơ yêu cầu hợp lệ.";
            return new CategoryEligibilityResponse(
                    category.getId(),
                    category.getCode(),
                    category.getName(),
                    category.getRiskLevel(),
                    category.isActive(),
                    category.isRequiresQualification(),
                    eligible,
                    reason,
                    Math.max(1, category.getPolicyVersion()),
                    List.of());
        }
        Map<UUID, CredentialEntity> credsByType = loadOrgCredentialsByType(ownerId);
        Map<UUID, List<CredentialDocumentSummary>> docsByCred = loadDocsByCredential(credsByType.values());
        return evaluateCategoryWithPreloaded(category, reqs, credsByType, docsByCred, now);
    }

    @Transactional(readOnly = true)
    public List<CategoryEligibilityResponse> evaluateAllCategories(UUID providerOrOrgId, String filterCategoryCode) {
        UUID ownerId = resolveCanonicalOwnerId(providerOrOrgId);
        List<ServiceCategoryEntity> categories;
        if (filterCategoryCode != null && !filterCategoryCode.isBlank()) {
            categories = categoryRepository
                    .findByCodeIgnoreCase(ServiceCategoryEntity.normalizeCode(filterCategoryCode))
                    .map(List::of)
                    .orElseGet(List::of);
        } else {
            categories = categoryRepository.findAllByOrderByDisplayOrderAscNameAsc();
        }
        if (categories.isEmpty()) {
            return List.of();
        }
        List<UUID> catIds = categories.stream().map(ServiceCategoryEntity::getId).toList();
        Map<UUID, List<CategoryRequirementEntity>> reqsByCat = requirementRepository
                .findByCategoryIdInOrderByDisplayOrderAscCreatedAtAsc(catIds)
                .stream()
                .collect(Collectors.groupingBy(CategoryRequirementEntity::getCategoryId));
        Map<UUID, CredentialEntity> credsByType = loadOrgCredentialsByType(ownerId);
        Map<UUID, List<CredentialDocumentSummary>> docsByCred = loadDocsByCredential(credsByType.values());
        Instant now = clock.instant();

        return categories.stream()
                .filter(cat -> (cat.isActive() && (cat.isRequiresQualification() || !reqsByCat.getOrDefault(cat.getId(), List.of()).isEmpty()))
                        || (filterCategoryCode != null && !filterCategoryCode.isBlank()))
                .map(cat -> evaluateCategoryWithPreloaded(
                        cat,
                        reqsByCat.getOrDefault(cat.getId(), List.of()),
                        credsByType,
                        docsByCred,
                        now))
                .toList();
    }

    public static EffectiveRequirementStatus resolveEffectiveStatus(
            CredentialEntity credential,
            boolean requiresExpiry,
            Instant now) {
        if (credential == null) {
            return EffectiveRequirementStatus.MISSING;
        }
        CredentialStatus raw = credential.getStatus();
        if (raw == CredentialStatus.REVOKED) {
            return EffectiveRequirementStatus.REVOKED;
        }
        if (raw == CredentialStatus.REJECTED) {
            return EffectiveRequirementStatus.REJECTED;
        }
        boolean expired = credential.getExpiresAt() != null && !credential.getExpiresAt().isAfter(now);
        if (expired) {
            return EffectiveRequirementStatus.EXPIRED;
        }
        if (raw == CredentialStatus.PENDING) {
            return EffectiveRequirementStatus.PENDING;
        }
        if (raw == CredentialStatus.VERIFIED) {
            if (requiresExpiry && credential.getExpiresAt() == null) {
                return EffectiveRequirementStatus.EXPIRED;
            }
            return EffectiveRequirementStatus.VERIFIED;
        }
        return EffectiveRequirementStatus.MISSING;
    }

    private CategoryEligibilityResponse evaluateCategoryWithPreloaded(
            ServiceCategoryEntity category,
            List<CategoryRequirementEntity> reqs,
            Map<UUID, CredentialEntity> credsByType,
            Map<UUID, List<CredentialDocumentSummary>> docsByCred,
            Instant now) {
        if (reqs.isEmpty()) {
            boolean eligible = !category.isRequiresQualification();
            String reason = eligible
                    ? null
                    : "Danh mục " + category.getCode() + " chưa cấu hình hồ sơ yêu cầu hợp lệ.";
            return new CategoryEligibilityResponse(
                    category.getId(),
                    category.getCode(),
                    category.getName(),
                    category.getRiskLevel(),
                    category.isActive(),
                    category.isRequiresQualification(),
                    eligible,
                    reason,
                    Math.max(1, category.getPolicyVersion()),
                    List.of());
        }

        List<RequirementEligibilityItem> items = reqs.stream()
                .map(req -> evaluateRequirement(req, credsByType, docsByCred, now))
                .toList();
        boolean allRequiredSatisfied = items.stream().allMatch(RequirementEligibilityItem::satisfied);
        String blockingReason = items.stream()
                .filter(i -> !i.satisfied())
                .map(i -> i.credentialTypeName() + ": " + i.statusReason())
                .collect(Collectors.joining("; "));
        return new CategoryEligibilityResponse(
                category.getId(),
                category.getCode(),
                category.getName(),
                category.getRiskLevel(),
                category.isActive(),
                items.stream().anyMatch(RequirementEligibilityItem::required),
                allRequiredSatisfied,
                allRequiredSatisfied ? null : blockingReason,
                Math.max(1, category.getPolicyVersion()),
                items);
    }

    private RequirementEligibilityItem evaluateRequirement(
            CategoryRequirementEntity req,
            Map<UUID, CredentialEntity> credsByType,
            Map<UUID, List<CredentialDocumentSummary>> docsByCred,
            Instant now) {
        if (req.getTargetScope() == CredentialTargetScope.TECHNICIAN) {
            boolean satisfied = !req.isRequired();
            return new RequirementEligibilityItem(
                    req.getId(),
                    req.getCredentialType().getId(),
                    req.getCredentialType().getCode(),
                    req.getCredentialType().getName(),
                    req.getTargetScope(),
                    req.isRequired(),
                    req.isRequiresExpiry(),
                    EffectiveRequirementStatus.BLOCKED,
                    satisfied,
                    "Xác minh chứng chỉ Kỹ thuật viên chưa khả dụng trong MVP-03.1 (dự kiến MVP-03.3).",
                    null,
                    null,
                    null,
                    null,
                    List.of());
        }

        CredentialEntity cred = credsByType.get(req.getCredentialType().getId());
        List<CredentialDocumentSummary> docs = cred == null ? List.of() : docsByCred.getOrDefault(cred.getId(), List.of());
        EffectiveRequirementStatus effective = resolveEffectiveStatus(cred, req.isRequiresExpiry(), now);
        if (effective == EffectiveRequirementStatus.VERIFIED && docs.isEmpty()) {
            effective = EffectiveRequirementStatus.MISSING;
        }
        boolean satisfied = !req.isRequired() || effective == EffectiveRequirementStatus.VERIFIED;
        String statusReason = switch (effective) {
            case VERIFIED -> "Hợp lệ";
            case PENDING -> "Đang chờ Admin xét duyệt";
            case REJECTED -> cred != null && cred.getRejectionReason() != null && !cred.getRejectionReason().isBlank()
                    ? "Bị từ chối: " + cred.getRejectionReason()
                    : "Hồ sơ bị từ chối";
            case REVOKED -> cred != null && cred.getRejectionReason() != null && !cred.getRejectionReason().isBlank()
                    ? "Đã thu hồi: " + cred.getRejectionReason()
                    : "Hồ sơ đã bị thu hồi";
            case EXPIRED -> cred != null && cred.getExpiresAt() == null && req.isRequiresExpiry()
                    ? "Thiếu ngày hết hạn theo chính sách danh mục"
                    : "Chứng chỉ đã hết hạn";
            case MISSING -> cred != null && cred.getStatus() == CredentialStatus.VERIFIED
                    ? "Thiếu tài liệu minh chứng hợp lệ"
                    : "Chưa nộp hồ sơ";
            case BLOCKED -> "Chưa hỗ trợ phạm vi này";
        };
        return new RequirementEligibilityItem(
                req.getId(),
                req.getCredentialType().getId(),
                req.getCredentialType().getCode(),
                req.getCredentialType().getName(),
                req.getTargetScope(),
                req.isRequired(),
                req.isRequiresExpiry(),
                effective,
                satisfied,
                statusReason,
                cred != null ? cred.getId() : null,
                cred != null ? cred.getStatus() : null,
                cred != null ? cred.getExpiresAt() : null,
                cred != null ? cred.getRejectionReason() : null,
                docs);
    }

    private UUID resolveCanonicalOwnerId(UUID providerOrOrgId) {
        if (providerOrOrgId == null) {
            return null;
        }
        return providerRepository.findById(providerOrOrgId)
                .or(() -> providerRepository.findByOrganizationId(providerOrOrgId))
                .map(ProviderEntity::getId)
                .orElse(providerOrOrgId);
    }

    private Map<UUID, UUID> resolveCanonicalOwnerIds(Set<UUID> providerOrOrgIds) {
        Map<UUID, UUID> ownerByInput = new HashMap<>();
        if (providerOrOrgIds == null || providerOrOrgIds.isEmpty()) {
            return ownerByInput;
        }
        for (ProviderEntity p : providerRepository.findAllById(providerOrOrgIds)) {
            ownerByInput.put(p.getId(), p.getId());
        }
        Set<UUID> remaining = providerOrOrgIds.stream()
                .filter(id -> !ownerByInput.containsKey(id))
                .collect(Collectors.toSet());
        if (!remaining.isEmpty()) {
            for (ProviderEntity p : providerRepository.findByOrganizationIdIn(remaining)) {
                if (p.getOrganizationId() != null) {
                    ownerByInput.put(p.getOrganizationId(), p.getId());
                }
            }
        }
        for (UUID id : providerOrOrgIds) {
            ownerByInput.putIfAbsent(id, id);
        }
        return ownerByInput;
    }

    private Map<UUID, Map<UUID, CredentialEntity>> loadOrgCredentialsByOwner(Set<UUID> ownerIds) {
        if (ownerIds == null || ownerIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Map<UUID, CredentialEntity>> grouped = new HashMap<>();
        for (CredentialEntity cred : credentialRepository
                .findByOwnerTypeAndOwnerIdInOrderByUpdatedAtDescCreatedAtDesc(
                        CredentialTargetScope.ORGANIZATION, ownerIds)) {
            grouped.computeIfAbsent(cred.getOwnerId(), ignored -> new HashMap<>())
                    .putIfAbsent(cred.getCredentialType().getId(), cred);
        }
        return grouped;
    }

    private Map<UUID, CredentialEntity> loadOrgCredentialsByType(UUID ownerId) {
        if (ownerId == null) {
            return Map.of();
        }
        return credentialRepository
                .findByOwnerTypeAndOwnerIdOrderByUpdatedAtDescCreatedAtDesc(CredentialTargetScope.ORGANIZATION, ownerId)
                .stream()
                .collect(Collectors.toMap(
                        c -> c.getCredentialType().getId(),
                        c -> c,
                        (a, b) -> a));
    }

    private Map<UUID, List<CredentialDocumentSummary>> loadDocsByCredential(Iterable<CredentialEntity> creds) {
        List<UUID> credIds = new java.util.ArrayList<>();
        for (CredentialEntity c : creds) {
            credIds.add(c.getId());
        }
        if (credIds.isEmpty()) {
            return Map.of();
        }
        return documentRepository.findByCredentialIdInOrderByCreatedAtAsc(credIds).stream()
                .collect(Collectors.groupingBy(
                        CredentialDocumentEntity::getCredentialId,
                        Collectors.mapping(CredentialDocumentSummary::from, Collectors.toList())));
    }
}
