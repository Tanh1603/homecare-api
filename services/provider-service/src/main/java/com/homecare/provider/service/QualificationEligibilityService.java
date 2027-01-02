package com.homecare.provider.service;

import com.homecare.common.domain.EntityStatus;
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
import com.homecare.provider.entity.Technician;
import com.homecare.provider.exception.ProviderErrorCode;
import com.homecare.provider.repository.CategoryRequirementRepository;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.TechnicianRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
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

    public record TechnicianCategoryQualification(
            boolean qualified,
            String blockingReason,
            List<RequirementEligibilityItem> requirements) {}

    private final ServiceCategoryRepository categoryRepository;
    private final CategoryRequirementRepository requirementRepository;
    private final CredentialRepository credentialRepository;
    private final CredentialDocumentRepository documentRepository;
    private final ProviderRepository providerRepository;
    private final TechnicianRepository technicianRepository;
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

        Map<UUID, Map<UUID, CredentialEntity>> credsByOwnerAndType = loadCredentialsByOwner(
                CredentialTargetScope.ORGANIZATION, ownerIds);
        List<CredentialEntity> allCreds = new ArrayList<>();
        credsByOwnerAndType.values().forEach(m -> allCreds.addAll(m.values()));

        boolean anyTechReqs = reqsByCat.values().stream()
                .flatMap(List::stream)
                .anyMatch(r -> r.getTargetScope() == CredentialTargetScope.TECHNICIAN);
        Map<UUID, List<Technician>> activeTechsByProvider = Map.of();
        Map<UUID, Map<UUID, CredentialEntity>> techCredsByTechId = Map.of();
        if (anyTechReqs && !ownerIds.isEmpty()) {
            List<Technician> activeTechs = technicianRepository.findByProviderIdInAndStatus(
                    ownerIds, EntityStatus.ACTIVE.name());
            activeTechsByProvider = activeTechs.stream()
                    .collect(Collectors.groupingBy(Technician::getProviderId));
            Set<UUID> techIds = activeTechs.stream().map(Technician::getId).collect(Collectors.toSet());
            techCredsByTechId = loadCredentialsByOwner(CredentialTargetScope.TECHNICIAN, techIds);
            techCredsByTechId.values().forEach(m -> allCreds.addAll(m.values()));
        }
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
            List<Technician> providerTechs = activeTechsByProvider.getOrDefault(ownerId, List.of());
            boolean eligible = evaluateCategoryWithPreloaded(
                            category, reqs, credsByType, providerTechs, techCredsByTechId, docsByCred, effectiveNow)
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
        Map<UUID, CredentialEntity> credsByType = loadCredentialsByType(CredentialTargetScope.ORGANIZATION, ownerId);
        List<CredentialEntity> allCreds = new ArrayList<>(credsByType.values());
        boolean hasTechReqs = reqs.stream().anyMatch(r -> r.getTargetScope() == CredentialTargetScope.TECHNICIAN);
        List<Technician> activeTechs = List.of();
        Map<UUID, Map<UUID, CredentialEntity>> techCredsByTechId = Map.of();
        if (hasTechReqs && ownerId != null) {
            activeTechs = technicianRepository.findByProviderIdAndStatus(ownerId, EntityStatus.ACTIVE.name());
            Set<UUID> techIds = activeTechs.stream().map(Technician::getId).collect(Collectors.toSet());
            techCredsByTechId = loadCredentialsByOwner(CredentialTargetScope.TECHNICIAN, techIds);
            techCredsByTechId.values().forEach(m -> allCreds.addAll(m.values()));
        }
        Map<UUID, List<CredentialDocumentSummary>> docsByCred = loadDocsByCredential(allCreds);
        return evaluateCategoryWithPreloaded(category, reqs, credsByType, activeTechs, techCredsByTechId, docsByCred, now);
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
        Map<UUID, CredentialEntity> credsByType = loadCredentialsByType(CredentialTargetScope.ORGANIZATION, ownerId);
        List<CredentialEntity> allCreds = new ArrayList<>(credsByType.values());

        boolean hasTechReqs = reqsByCat.values().stream()
                .flatMap(List::stream)
                .anyMatch(r -> r.getTargetScope() == CredentialTargetScope.TECHNICIAN);
        List<Technician> activeTechs = List.of();
        Map<UUID, Map<UUID, CredentialEntity>> techCredsByTechId = Map.of();
        if (hasTechReqs && ownerId != null) {
            activeTechs = technicianRepository.findByProviderIdAndStatus(ownerId, EntityStatus.ACTIVE.name());
            Set<UUID> techIds = activeTechs.stream().map(Technician::getId).collect(Collectors.toSet());
            techCredsByTechId = loadCredentialsByOwner(CredentialTargetScope.TECHNICIAN, techIds);
            techCredsByTechId.values().forEach(m -> allCreds.addAll(m.values()));
        }
        Map<UUID, List<CredentialDocumentSummary>> docsByCred = loadDocsByCredential(allCreds);
        Instant now = clock.instant();

        List<Technician> finalActiveTechs = activeTechs;
        Map<UUID, Map<UUID, CredentialEntity>> finalTechCreds = techCredsByTechId;
        return categories.stream()
                .filter(cat -> (cat.isActive() && (cat.isRequiresQualification() || !reqsByCat.getOrDefault(cat.getId(), List.of()).isEmpty()))
                        || (filterCategoryCode != null && !filterCategoryCode.isBlank()))
                .map(cat -> evaluateCategoryWithPreloaded(
                        cat,
                        reqsByCat.getOrDefault(cat.getId(), List.of()),
                        credsByType,
                        finalActiveTechs,
                        finalTechCreds,
                        docsByCred,
                        now))
                .toList();
    }

    @Transactional(readOnly = true)
    public TechnicianCategoryQualification evaluateTechnicianForCategory(
            Technician technician, String categoryCode, Instant now) {
        if (technician == null) {
            return new TechnicianCategoryQualification(false, "Kỹ thuật viên không tồn tại.", List.of());
        }
        if (categoryCode == null || categoryCode.isBlank()) {
            return new TechnicianCategoryQualification(false, "Thiếu mã danh mục dịch vụ.", List.of());
        }
        Instant effectiveNow = now != null ? now : clock.instant();
        Optional<ServiceCategoryEntity> catOpt = categoryRepository.findByCodeIgnoreCase(
                ServiceCategoryEntity.normalizeCode(categoryCode));
        if (catOpt.isEmpty()) {
            return new TechnicianCategoryQualification(
                    false, "Danh mục dịch vụ không tồn tại: " + categoryCode.trim(), List.of());
        }
        List<CategoryRequirementEntity> techReqs = requirementRepository
                .findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(catOpt.get().getId())
                .stream()
                .filter(r -> r.getTargetScope() == CredentialTargetScope.TECHNICIAN)
                .toList();
        if (techReqs.stream().noneMatch(CategoryRequirementEntity::isRequired)) {
            return new TechnicianCategoryQualification(true, null, List.of());
        }
        Map<UUID, CredentialEntity> techCreds = loadCredentialsByType(
                CredentialTargetScope.TECHNICIAN, technician.getId());
        Map<UUID, List<CredentialDocumentSummary>> docsByCred = loadDocsByCredential(techCreds.values());
        List<RequirementEligibilityItem> items = techReqs.stream()
                .map(req -> buildSingleOwnerRequirementItem(req, techCreds, docsByCred, effectiveNow))
                .toList();
        boolean qualified = items.stream().allMatch(RequirementEligibilityItem::satisfied);
        String blockingReason = qualified
                ? null
                : items.stream()
                        .filter(i -> !i.satisfied())
                        .map(i -> i.credentialTypeName() + ": " + i.statusReason())
                        .collect(Collectors.joining("; "));
        return new TechnicianCategoryQualification(qualified, blockingReason, items);
    }

    @Transactional(readOnly = true)
    public Map<UUID, Boolean> evaluateTechniciansQualifiedForCategory(
            Collection<Technician> technicians, String categoryCode, Instant now) {
        if (technicians == null || technicians.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Boolean> results = new HashMap<>(technicians.size());
        if (categoryCode == null || categoryCode.isBlank()) {
            technicians.forEach(t -> results.put(t.getId(), false));
            return results;
        }
        Optional<ServiceCategoryEntity> catOpt = categoryRepository.findByCodeIgnoreCase(
                ServiceCategoryEntity.normalizeCode(categoryCode));
        if (catOpt.isEmpty()) {
            technicians.forEach(t -> results.put(t.getId(), false));
            return results;
        }
        List<CategoryRequirementEntity> techReqs = requirementRepository
                .findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(catOpt.get().getId())
                .stream()
                .filter(r -> r.getTargetScope() == CredentialTargetScope.TECHNICIAN)
                .toList();
        if (techReqs.stream().noneMatch(CategoryRequirementEntity::isRequired)) {
            technicians.forEach(t -> results.put(t.getId(), true));
            return results;
        }
        Instant effectiveNow = now != null ? now : clock.instant();
        Set<UUID> techIds = technicians.stream().map(Technician::getId).collect(Collectors.toSet());
        Map<UUID, Map<UUID, CredentialEntity>> credsByTech = loadCredentialsByOwner(
                CredentialTargetScope.TECHNICIAN, techIds);
        List<CredentialEntity> allCreds = credsByTech.values().stream()
                .flatMap(m -> m.values().stream())
                .toList();
        Map<UUID, List<CredentialDocumentSummary>> docsByCred = loadDocsByCredential(allCreds);
        for (Technician tech : technicians) {
            Map<UUID, CredentialEntity> techCreds = credsByTech.getOrDefault(tech.getId(), Map.of());
            boolean qualified = techReqs.stream()
                    .allMatch(req -> buildSingleOwnerRequirementItem(req, techCreds, docsByCred, effectiveNow).satisfied());
            results.put(tech.getId(), qualified);
        }
        return results;
    }

    @Transactional(readOnly = true)
    public Map<UUID, String> evaluateTechniciansQualificationFailureReasons(
            Collection<Technician> technicians, String categoryCode, Instant now) {
        if (technicians == null || technicians.isEmpty()) {
            return Map.of();
        }
        Map<UUID, String> results = new HashMap<>(technicians.size());
        if (categoryCode == null || categoryCode.isBlank()) {
            technicians.forEach(t -> results.put(t.getId(), "TECHNICIAN_QUALIFICATION_REQUIRED"));
            return results;
        }
        Optional<ServiceCategoryEntity> catOpt = categoryRepository.findByCodeIgnoreCase(
                ServiceCategoryEntity.normalizeCode(categoryCode));
        if (catOpt.isEmpty()) {
            technicians.forEach(t -> results.put(t.getId(), "TECHNICIAN_QUALIFICATION_REQUIRED"));
            return results;
        }
        List<CategoryRequirementEntity> techReqs = requirementRepository
                .findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(catOpt.get().getId())
                .stream()
                .filter(r -> r.getTargetScope() == CredentialTargetScope.TECHNICIAN)
                .toList();
        if (techReqs.stream().noneMatch(CategoryRequirementEntity::isRequired)) {
            technicians.forEach(t -> results.put(t.getId(), ""));
            return results;
        }
        Instant effectiveNow = now != null ? now : clock.instant();
        Set<UUID> techIds = technicians.stream().map(Technician::getId).collect(Collectors.toSet());
        Map<UUID, Map<UUID, CredentialEntity>> credsByTech = loadCredentialsByOwner(
                CredentialTargetScope.TECHNICIAN, techIds);
        List<CredentialEntity> allCreds = credsByTech.values().stream()
                .flatMap(m -> m.values().stream())
                .toList();
        Map<UUID, List<CredentialDocumentSummary>> docsByCred = loadDocsByCredential(allCreds);
        for (Technician tech : technicians) {
            Map<UUID, CredentialEntity> techCreds = credsByTech.getOrDefault(tech.getId(), Map.of());
            List<RequirementEligibilityItem> unsatisfied = techReqs.stream()
                    .map(req -> buildSingleOwnerRequirementItem(req, techCreds, docsByCred, effectiveNow))
                    .filter(item -> !item.satisfied())
                    .toList();
            if (unsatisfied.isEmpty()) {
                results.put(tech.getId(), "");
            } else if (unsatisfied.stream().anyMatch(i -> i.effectiveStatus() == EffectiveRequirementStatus.EXPIRED)) {
                results.put(tech.getId(), "TECHNICIAN_CREDENTIAL_EXPIRED");
            } else if (unsatisfied.stream().anyMatch(i -> i.effectiveStatus() == EffectiveRequirementStatus.PENDING)) {
                results.put(tech.getId(), "TECHNICIAN_CREDENTIAL_PENDING");
            } else if (unsatisfied.stream().anyMatch(i -> i.effectiveStatus() == EffectiveRequirementStatus.REJECTED)) {
                results.put(tech.getId(), "TECHNICIAN_CREDENTIAL_REJECTED");
            } else {
                results.put(tech.getId(), "TECHNICIAN_QUALIFICATION_REQUIRED");
            }
        }
        return results;
    }

    @Transactional(readOnly = true)
    public List<CategoryEligibilityResponse> evaluateTechnicianCategories(
            Technician technician, String filterCategoryCode) {
        if (technician == null) {
            return List.of();
        }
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
        Map<UUID, List<CategoryRequirementEntity>> techReqsByCat = requirementRepository
                .findByCategoryIdInOrderByDisplayOrderAscCreatedAtAsc(catIds)
                .stream()
                .filter(r -> r.getTargetScope() == CredentialTargetScope.TECHNICIAN)
                .collect(Collectors.groupingBy(CategoryRequirementEntity::getCategoryId));
        Map<UUID, CredentialEntity> techCreds = loadCredentialsByType(
                CredentialTargetScope.TECHNICIAN, technician.getId());
        Map<UUID, List<CredentialDocumentSummary>> docsByCred = loadDocsByCredential(techCreds.values());
        Instant now = clock.instant();

        return categories.stream()
                .filter(cat -> {
                    List<CategoryRequirementEntity> techReqs = techReqsByCat.getOrDefault(cat.getId(), List.of());
                    if (filterCategoryCode != null && !filterCategoryCode.isBlank()) {
                        return true;
                    }
                    return cat.isActive()
                            && !techReqs.isEmpty()
                            && SpecialtyMatcher.matchesCategory(technician.getSpecialties(), cat.getCode());
                })
                .map(cat -> {
                    List<CategoryRequirementEntity> techReqs = techReqsByCat.getOrDefault(cat.getId(), List.of());
                    List<RequirementEligibilityItem> items = techReqs.stream()
                            .map(req -> buildSingleOwnerRequirementItem(req, techCreds, docsByCred, now))
                            .toList();
                    boolean eligible = items.stream().allMatch(RequirementEligibilityItem::satisfied);
                    String blockingReason = eligible
                            ? null
                            : items.stream()
                                    .filter(i -> !i.satisfied())
                                    .map(i -> i.credentialTypeName() + ": " + i.statusReason())
                                    .collect(Collectors.joining("; "));
                    return new CategoryEligibilityResponse(
                            cat.getId(),
                            cat.getCode(),
                            cat.getName(),
                            cat.getRiskLevel(),
                            cat.isActive(),
                            items.stream().anyMatch(RequirementEligibilityItem::required),
                            eligible,
                            blockingReason,
                            Math.max(1, cat.getPolicyVersion()),
                            items);
                })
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
            List<Technician> activeTechs,
            Map<UUID, Map<UUID, CredentialEntity>> techCredsByTechId,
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

        List<Technician> matchingTechs = activeTechs.stream()
                .filter(t -> SpecialtyMatcher.matchesCategory(t.getSpecialties(), category.getCode()))
                .toList();
        List<CategoryRequirementEntity> techReqs = reqs.stream()
                .filter(r -> r.getTargetScope() == CredentialTargetScope.TECHNICIAN)
                .toList();
        int qualifiedMatchingTechCount = 0;
        if (!techReqs.isEmpty()) {
            for (Technician tech : matchingTechs) {
                Map<UUID, CredentialEntity> techCreds = techCredsByTechId.getOrDefault(tech.getId(), Map.of());
                boolean allTechReqSatisfied = techReqs.stream()
                        .allMatch(req -> buildSingleOwnerRequirementItem(req, techCreds, docsByCred, now).satisfied());
                if (allTechReqSatisfied) {
                    qualifiedMatchingTechCount++;
                }
            }
        }

        int finalQualifiedCount = qualifiedMatchingTechCount;
        List<RequirementEligibilityItem> items = reqs.stream()
                .map(req -> req.getTargetScope() == CredentialTargetScope.TECHNICIAN
                        ? evaluateAggregateTechnicianRequirement(
                                req, matchingTechs, techCredsByTechId, docsByCred, finalQualifiedCount, now)
                        : buildSingleOwnerRequirementItem(req, credsByType, docsByCred, now))
                .toList();

        boolean orgAndPerReqSatisfied = items.stream().allMatch(RequirementEligibilityItem::satisfied);
        boolean hasRequiredTechReqs = techReqs.stream().anyMatch(CategoryRequirementEntity::isRequired);
        boolean eligible = orgAndPerReqSatisfied && (!hasRequiredTechReqs || qualifiedMatchingTechCount > 0);
        String blockingReason = items.stream()
                .filter(i -> !i.satisfied())
                .map(i -> i.credentialTypeName() + ": " + i.statusReason())
                .collect(Collectors.joining("; "));
        if (!eligible && blockingReason.isBlank() && hasRequiredTechReqs && qualifiedMatchingTechCount == 0) {
            blockingReason = "Cần ít nhất 1 kỹ thuật viên đúng chuyên môn đạt đồng thời tất cả chứng chỉ kỹ thuật viên bắt buộc.";
        }
        return new CategoryEligibilityResponse(
                category.getId(),
                category.getCode(),
                category.getName(),
                category.getRiskLevel(),
                category.isActive(),
                items.stream().anyMatch(RequirementEligibilityItem::required),
                eligible,
                eligible ? null : blockingReason,
                Math.max(1, category.getPolicyVersion()),
                items);
    }

    private RequirementEligibilityItem evaluateAggregateTechnicianRequirement(
            CategoryRequirementEntity req,
            List<Technician> matchingTechs,
            Map<UUID, Map<UUID, CredentialEntity>> techCredsByTechId,
            Map<UUID, List<CredentialDocumentSummary>> docsByCred,
            int qualifiedMatchingTechCount,
            Instant now) {
        if (matchingTechs.isEmpty()) {
            boolean satisfied = !req.isRequired();
            return new RequirementEligibilityItem(
                    req.getId(),
                    req.getCredentialType().getId(),
                    req.getCredentialType().getCode(),
                    req.getCredentialType().getName(),
                    req.getTargetScope(),
                    req.isRequired(),
                    req.isRequiresExpiry(),
                    EffectiveRequirementStatus.MISSING,
                    satisfied,
                    "Chưa có kỹ thuật viên hoạt động phù hợp chuyên môn",
                    null,
                    null,
                    null,
                    null,
                    List.of());
        }

        int verifiedCount = 0;
        EffectiveRequirementStatus bestStatus = EffectiveRequirementStatus.MISSING;
        for (Technician tech : matchingTechs) {
            Map<UUID, CredentialEntity> techCreds = techCredsByTechId.getOrDefault(tech.getId(), Map.of());
            RequirementEligibilityItem techItem = buildSingleOwnerRequirementItem(req, techCreds, docsByCred, now);
            EffectiveRequirementStatus st = techItem.effectiveStatus();
            if (st == EffectiveRequirementStatus.VERIFIED) {
                verifiedCount++;
            }
            if (statusRank(st) > statusRank(bestStatus)) {
                bestStatus = st;
            }
        }

        boolean satisfied = !req.isRequired() || (verifiedCount > 0 && qualifiedMatchingTechCount > 0);
        String statusReason = switch (bestStatus) {
            case VERIFIED -> qualifiedMatchingTechCount > 0
                    ? verifiedCount + "/" + matchingTechs.size() + " KTV đạt chứng chỉ hợp lệ"
                    : verifiedCount + "/" + matchingTechs.size() + " KTV có chứng chỉ này, nhưng chưa có 1 KTV đạt đủ tất cả chứng chỉ bắt buộc";
            case PENDING -> "Đang chờ Admin duyệt chứng chỉ KTV";
            case EXPIRED -> "Chứng chỉ KTV đã hết hạn hoặc thiếu ngày hết hạn";
            case REJECTED -> "Chứng chỉ KTV bị từ chối";
            case REVOKED -> "Chứng chỉ KTV đã bị thu hồi";
            case MISSING -> "Chưa có KTV đúng chuyên môn nộp chứng chỉ này";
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
                bestStatus,
                satisfied,
                statusReason,
                null,
                null,
                null,
                null,
                List.of());
    }

    private static int statusRank(EffectiveRequirementStatus status) {
        return switch (status) {
            case VERIFIED -> 5;
            case PENDING -> 4;
            case EXPIRED -> 3;
            case REJECTED -> 2;
            case REVOKED -> 1;
            default -> 0;
        };
    }

    private RequirementEligibilityItem buildSingleOwnerRequirementItem(
            CategoryRequirementEntity req,
            Map<UUID, CredentialEntity> credsByType,
            Map<UUID, List<CredentialDocumentSummary>> docsByCred,
            Instant now) {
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

    private Map<UUID, Map<UUID, CredentialEntity>> loadCredentialsByOwner(
            CredentialTargetScope ownerType, Set<UUID> ownerIds) {
        if (ownerIds == null || ownerIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Map<UUID, CredentialEntity>> grouped = new HashMap<>();
        for (CredentialEntity cred : credentialRepository
                .findByOwnerTypeAndOwnerIdInOrderByUpdatedAtDescCreatedAtDesc(ownerType, ownerIds)) {
            grouped.computeIfAbsent(cred.getOwnerId(), ignored -> new HashMap<>())
                    .putIfAbsent(cred.getCredentialType().getId(), cred);
        }
        return grouped;
    }

    private Map<UUID, CredentialEntity> loadCredentialsByType(CredentialTargetScope ownerType, UUID ownerId) {
        if (ownerId == null) {
            return Map.of();
        }
        return credentialRepository
                .findByOwnerTypeAndOwnerIdOrderByUpdatedAtDescCreatedAtDesc(ownerType, ownerId)
                .stream()
                .collect(Collectors.toMap(
                        c -> c.getCredentialType().getId(),
                        c -> c,
                        (a, b) -> a));
    }

    private Map<UUID, List<CredentialDocumentSummary>> loadDocsByCredential(Iterable<CredentialEntity> creds) {
        List<UUID> credIds = new ArrayList<>();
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
