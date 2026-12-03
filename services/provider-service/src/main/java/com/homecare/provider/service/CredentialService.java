package com.homecare.provider.service;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.provider.entity.CategoryRequirementEntity;
import com.homecare.provider.entity.CredentialDocumentEntity;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialHistoryEntity;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.CredentialTypeEntity;
import com.homecare.provider.entity.EffectiveRequirementStatus;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.exception.ProviderErrorCode;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.media.ProviderMediaAdapter.AuthoritativeMediaItem;
import com.homecare.provider.organization.entity.OrganizationEntity;
import com.homecare.provider.organization.entity.OrganizationStatus;
import com.homecare.provider.organization.entity.ProviderOutboxEventEntity;
import com.homecare.provider.organization.repository.OrganizationMemberRepository;
import com.homecare.provider.organization.repository.OrganizationRepository;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.organization.service.OrganizationDomainService;
import com.homecare.provider.repository.CategoryRequirementRepository;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialHistoryRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.CredentialTypeRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.service.QualificationEligibilityService.CredentialDocumentSummary;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class CredentialService {

    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Z0-9_]{2,60}$");
    private static final Set<String> REVIEW_HISTORY_EVENTS = Set.of("VERIFIED", "REJECTED", "REVOKED");
    private static final Set<String> REUSABLE_MEDIA_STATUSES = Set.of("ATTACHED", "RESERVED", "VERIFIED");
    private static final Set<String> ALLOWED_IDENTITY_DOC_TYPES = Set.of(
            "COMPANY", "HOUSEHOLD_BUSINESS", "INDIVIDUAL", "IDENTITY", "BUSINESS_LICENSE", "TAX_REGISTRATION");
    private static final String DEFAULT_LEGACY_EVIDENCE_BUCKET = "organization-evidence";

    public record CredentialTypeResponse(
            UUID id,
            String code,
            String name,
            String description,
            CredentialTargetScope defaultTargetScope,
            boolean defaultRequiresExpiry,
            boolean active,
            long linkedRequirementCount,
            Instant createdAt,
            Instant updatedAt) {}

    public record SaveCredentialTypeRequest(
            String code,
            String name,
            String description,
            CredentialTargetScope defaultTargetScope,
            Boolean defaultRequiresExpiry,
            Boolean active) {}

    public record CredentialDocumentInput(
            UUID mediaId,
            String objectKey,
            String bucket,
            String fileName,
            String contentType,
            Long fileSize) {}

    public record UpsertCredentialRequest(
            Instant expiresAt,
            String certificateNumber,
            String issuedBy,
            Instant issuedAt,
            List<CredentialDocumentInput> documents,
            String evidenceRefs) {}

    public record CredentialResponse(
            UUID id,
            CredentialTargetScope ownerType,
            UUID ownerId,
            UUID credentialTypeId,
            String credentialTypeCode,
            String credentialTypeName,
            String certificateNumber,
            String issuedBy,
            Instant issuedAt,
            Instant expiresAt,
            CredentialStatus status,
            EffectiveRequirementStatus effectiveStatus,
            String rejectionReason,
            String verifiedBy,
            Instant verifiedAt,
            List<String> requiredByCategoryCodes,
            List<CredentialDocumentSummary> documents,
            Instant createdAt,
            Instant updatedAt) {}

    public record CredentialHistoryResponse(
            UUID id,
            UUID credentialId,
            String eventType,
            CredentialStatus status,
            String certificateNumber,
            String issuedBy,
            Instant issuedAt,
            Instant expiresAt,
            String reason,
            String actorId,
            List<CredentialDocumentSummary> documents,
            Instant occurredAt) {}

    private final CredentialTypeRepository credentialTypeRepository;
    private final CategoryRequirementRepository requirementRepository;
    private final CredentialRepository credentialRepository;
    private final CredentialDocumentRepository documentRepository;
    private final CredentialHistoryRepository historyRepository;
    private final ServiceCategoryRepository categoryRepository;
    private final ServiceOfferingRepository offeringRepository;
    private final ProviderRepository providerRepository;
    private final OrganizationRepository organizationRepository;
    private final OrganizationMemberRepository organizationMemberRepository;
    private final ProviderOutboxEventRepository outboxRepository;
    private final ProviderMediaAdapter mediaAdapter;
    private final QualificationEligibilityService eligibilityService;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public CredentialService(
            CredentialTypeRepository credentialTypeRepository,
            CategoryRequirementRepository requirementRepository,
            CredentialRepository credentialRepository,
            CredentialDocumentRepository documentRepository,
            CredentialHistoryRepository historyRepository,
            ServiceCategoryRepository categoryRepository,
            ServiceOfferingRepository offeringRepository,
            ProviderRepository providerRepository,
            OrganizationRepository organizationRepository,
            OrganizationMemberRepository organizationMemberRepository,
            ProviderOutboxEventRepository outboxRepository,
            ProviderMediaAdapter mediaAdapter,
            QualificationEligibilityService eligibilityService,
            ObjectMapper objectMapper) {
        this(credentialTypeRepository, requirementRepository, credentialRepository, documentRepository,
                historyRepository, categoryRepository, offeringRepository, providerRepository,
                organizationRepository, organizationMemberRepository, outboxRepository,
                mediaAdapter, eligibilityService, objectMapper, Clock.systemUTC());
    }

    CredentialService(
            CredentialTypeRepository credentialTypeRepository,
            CategoryRequirementRepository requirementRepository,
            CredentialRepository credentialRepository,
            CredentialDocumentRepository documentRepository,
            CredentialHistoryRepository historyRepository,
            ServiceCategoryRepository categoryRepository,
            ServiceOfferingRepository offeringRepository,
            ProviderRepository providerRepository,
            OrganizationRepository organizationRepository,
            OrganizationMemberRepository organizationMemberRepository,
            ProviderOutboxEventRepository outboxRepository,
            ProviderMediaAdapter mediaAdapter,
            QualificationEligibilityService eligibilityService,
            ObjectMapper objectMapper,
            Clock clock) {
        this.credentialTypeRepository = credentialTypeRepository;
        this.requirementRepository = requirementRepository;
        this.credentialRepository = credentialRepository;
        this.documentRepository = documentRepository;
        this.historyRepository = historyRepository;
        this.categoryRepository = categoryRepository;
        this.offeringRepository = offeringRepository;
        this.providerRepository = providerRepository;
        this.organizationRepository = organizationRepository;
        this.organizationMemberRepository = organizationMemberRepository;
        this.outboxRepository = outboxRepository;
        this.mediaAdapter = mediaAdapter;
        this.eligibilityService = eligibilityService;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<CredentialTypeResponse> listCredentialTypes(String q, Boolean active) {
        String normalizedQ = trimToNull(q);
        List<CredentialTypeEntity> types = credentialTypeRepository.search(normalizedQ, active);
        Map<UUID, Long> reqCounts = requirementRepository.findAll().stream()
                .collect(Collectors.groupingBy(r -> r.getCredentialType().getId(), Collectors.counting()));
        return types.stream()
                .map(t -> toTypeResponse(t, reqCounts.getOrDefault(t.getId(), 0L)))
                .toList();
    }

    @Transactional
    public CredentialTypeResponse createCredentialType(SaveCredentialTypeRequest req, String adminUserId) {
        if (req == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Request body is required.");
        }
        String code = CredentialTypeEntity.normalizeCode(req.code());
        if (!CODE_PATTERN.matcher(code).matches()) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Credential type code must match ^[A-Z0-9_]{2,60}$");
        }
        if (credentialTypeRepository.existsByCodeIgnoreCase(code)) {
            throw new DomainException(CommonErrorCode.CONFLICT, "Credential type code already exists: " + code);
        }
        String name = validateRequiredText(req.name(), 150, "name");
        String description = validateOptionalText(req.description(), 500, "description");
        Instant now = clock.instant();
        CredentialTypeEntity saved = credentialTypeRepository.save(CredentialTypeEntity.builder()
                .id(UUID.randomUUID())
                .code(code)
                .name(name)
                .description(description)
                .defaultTargetScope(req.defaultTargetScope() != null
                        ? req.defaultTargetScope()
                        : CredentialTargetScope.ORGANIZATION)
                .defaultRequiresExpiry(req.defaultRequiresExpiry() == null || req.defaultRequiresExpiry())
                .active(req.active() == null || req.active())
                .createdAt(now)
                .updatedAt(now)
                .createdBy(adminUserId)
                .updatedBy(adminUserId)
                .build());
        return toTypeResponse(saved, 0L);
    }

    @Transactional
    public CredentialTypeResponse updateCredentialType(UUID id, SaveCredentialTypeRequest req, String adminUserId) {
        if (req == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Request body is required.");
        }
        CredentialTypeEntity existing = credentialTypeRepository.findById(id)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Credential type not found."));
        if (req.code() != null && !req.code().isBlank()
                && !existing.getCode().equals(CredentialTypeEntity.normalizeCode(req.code()))) {
            throw new DomainException(CommonErrorCode.CONFLICT, "Credential type code is immutable.");
        }
        if (req.name() != null) {
            existing.setName(validateRequiredText(req.name(), 150, "name"));
        }
        if (req.description() != null) {
            existing.setDescription(validateOptionalText(req.description(), 500, "description"));
        }
        if (req.defaultTargetScope() != null) {
            existing.setDefaultTargetScope(req.defaultTargetScope());
        }
        if (req.defaultRequiresExpiry() != null) {
            existing.setDefaultRequiresExpiry(req.defaultRequiresExpiry());
        }
        if (req.active() != null) {
            existing.setActive(req.active());
        }
        existing.setUpdatedAt(clock.instant());
        existing.setUpdatedBy(adminUserId);
        CredentialTypeEntity saved = credentialTypeRepository.save(existing);
        long linkedCount = requirementRepository.findByCredentialTypeId(saved.getId()).size();
        return toTypeResponse(saved, linkedCount);
    }

    @Transactional(readOnly = true)
    public List<CredentialResponse> listCurrentOrgCredentials(UUID providerOrOrgId) {
        UUID providerId = resolveProviderId(providerOrOrgId);
        return listCredentialsForOwner(providerId);
    }

    @Transactional(readOnly = true)
    public List<CredentialResponse> listAdminProviderCredentials(UUID providerOrOrgId) {
        UUID providerId = resolveProviderId(providerOrOrgId);
        return listCredentialsForOwner(providerId);
    }

    @Transactional
    public CredentialResponse submitOrgCredential(
            UUID credentialTypeId, UpsertCredentialRequest req, ActorContext actor) {
        requireOrgServiceManager(actor);
        if (req == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Request body is required.");
        }
        ProviderEntity provider = resolveProviderEntity(actor.organizationId());
        CredentialTypeEntity type = credentialTypeRepository.findById(credentialTypeId)
                .filter(CredentialTypeEntity::isActive)
                .orElseThrow(() -> new DomainException(
                        CommonErrorCode.RESOURCE_NOT_FOUND, "Credential type not found or inactive."));

        List<CredentialDocumentInput> normalizedDocs = normalizeDocumentInputs(req);
        if (normalizedDocs.isEmpty()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Vui lòng đính kèm ít nhất 1 tài liệu minh chứng.");
        }

        List<CategoryRequirementEntity> linkedReqs = requirementRepository.findByCredentialTypeId(type.getId());
        boolean expiryRequired = linkedReqs.stream().anyMatch(CategoryRequirementEntity::isRequiresExpiry);
        Instant now = clock.instant();
        if (expiryRequired && req.expiresAt() == null) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Chứng chỉ " + type.getName() + " bắt buộc nhập ngày hết hạn.");
        }
        if (req.expiresAt() != null && !req.expiresAt().isAfter(now)) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Ngày hết hạn chứng chỉ phải ở tương lai.");
        }

        CredentialEntity existing = credentialRepository
                .findByOwnerTypeAndOwnerIdAndCredentialTypeId(
                        CredentialTargetScope.ORGANIZATION, provider.getId(), type.getId())
                .orElse(null);

        boolean wasVerified = existing != null && existing.getStatus() == CredentialStatus.VERIFIED;
        UUID credId = existing != null ? existing.getId() : UUID.randomUUID();
        List<CredentialDocumentEntity> previousDocs = existing != null
                ? documentRepository.findByCredentialIdOrderByCreatedAtAsc(credId)
                : List.of();
        List<UUID> previousMediaIds = previousDocs.stream()
                .map(CredentialDocumentEntity::getMediaId)
                .filter(Objects::nonNull)
                .toList();
        List<CredentialHistoryEntity> historyEntries = existing != null
                ? historyRepository.findByCredentialIdOrderByOccurredAtDesc(credId)
                : List.of();

        ResolvedSubmissionDocuments resolvedSubmission = resolveSubmissionDocuments(
                credId, provider, actor, normalizedDocs, previousDocs, historyEntries);

        List<UUID> nextMediaIds = resolvedSubmission.nextMediaIds();
        Set<UUID> reviewedMediaIds = resolvedSubmission.reviewedMediaIds();
        List<UUID> addedMediaIds = resolvedSubmission.addedMediaIds();
        // Preserve only media referenced in reviewed history (VERIFIED/REJECTED/REVOKED);
        // unreviewed draft media superseded by resubmission is detached cleanly.
        List<UUID> removedMediaIds = previousMediaIds.stream()
                .filter(id -> !nextMediaIds.contains(id) && !reviewedMediaIds.contains(id))
                .distinct()
                .toList();

        Map<UUID, AuthoritativeMediaItem> reservedByMediaId = Map.of();
        if (!addedMediaIds.isEmpty()) {
            List<AuthoritativeMediaItem> reserved = mediaAdapter.reserveMediaIdsWithMetadata(
                    actor.userId(), actor.organizationId(), MediaPurpose.PRIVATE_DOCUMENT,
                    "CREDENTIAL", credId, addedMediaIds, removedMediaIds, now);
            reservedByMediaId = indexMediaItemsById(addedMediaIds, reserved);
        } else if (!removedMediaIds.isEmpty()) {
            mediaAdapter.enqueueDetached("CREDENTIAL", credId, removedMediaIds, now);
        }

        List<CredentialDocumentEntity> preparedDocs = buildCredentialDocumentEntities(
                credId, actor.userId(), now, resolvedSubmission.plannedDocs(), reservedByMediaId);

        CredentialEntity entity = existing != null
                ? existing
                : CredentialEntity.builder()
                        .id(credId)
                        .ownerType(CredentialTargetScope.ORGANIZATION)
                        .ownerId(provider.getId())
                        .credentialType(type)
                        .createdAt(now)
                        .createdBy(actor.userId())
                        .build();

        entity.setCertificateNumber(validateOptionalText(req.certificateNumber(), 100, "certificateNumber"));
        entity.setIssuedBy(validateOptionalText(req.issuedBy(), 150, "issuedBy"));
        entity.setIssuedAt(req.issuedAt());
        entity.setExpiresAt(req.expiresAt());
        entity.setStatus(CredentialStatus.PENDING);
        entity.setRejectionReason(null);
        entity.setVerifiedBy(null);
        entity.setVerifiedAt(null);
        entity.setUpdatedAt(now);
        entity.setUpdatedBy(actor.userId());

        CredentialEntity saved = credentialRepository.save(entity);

        if (existing != null) {
            documentRepository.deleteByCredentialId(saved.getId());
            documentRepository.flush();
        }
        List<CredentialDocumentEntity> savedDocs = documentRepository.saveAll(preparedDocs);

        recordHistory(
                saved,
                existing == null ? "SUBMITTED" : "RESUBMITTED",
                null,
                actor.userId(),
                savedDocs,
                now);

        if (wasVerified) {
            deactivateIneligibleActiveOfferings(provider.getId(), "CREDENTIAL_RESUBMITTED", now);
        }
        return toCredentialResponse(saved, savedDocs, linkedReqs, resolveCategoryCodesById(linkedReqs), now);
    }

    @Transactional
    public void deleteOrgCredential(UUID credentialId, ActorContext actor) {
        requireOrgServiceManager(actor);
        ProviderEntity provider = resolveProviderEntity(actor.organizationId());
        CredentialEntity existing = credentialRepository.findById(credentialId)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Credential not found."));
        if (existing.getOwnerType() != CredentialTargetScope.ORGANIZATION
                || !existing.getOwnerId().equals(provider.getId())) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "Credential does not belong to organization.");
        }
        if (hasAuditHistory(existing)) {
            throw new DomainException(
                    CommonErrorCode.CONFLICT,
                    "Không thể xóa chứng chỉ đã được duyệt, từ chối, thu hồi hoặc có lịch sử xét duyệt. Vui lòng nộp bản cập nhật mới nếu cần thay thế hoặc gia hạn.");
        }
        List<CredentialDocumentEntity> docs = documentRepository.findByCredentialIdOrderByCreatedAtAsc(existing.getId());
        List<UUID> mediaIds = docs.stream()
                .map(CredentialDocumentEntity::getMediaId)
                .filter(Objects::nonNull)
                .toList();

        Instant now = clock.instant();
        historyRepository.deleteByCredentialId(existing.getId());
        documentRepository.deleteByCredentialId(existing.getId());
        credentialRepository.delete(existing);
        credentialRepository.flush();

        deactivateIneligibleActiveOfferings(provider.getId(), "CREDENTIAL_REMOVED", now);
        if (!mediaIds.isEmpty()) {
            mediaAdapter.enqueueDetached("CREDENTIAL", existing.getId(), mediaIds, now);
        }
    }

    @Transactional(readOnly = true)
    public List<CredentialHistoryResponse> listAdminCredentialHistory(UUID credentialId) {
        if (!credentialRepository.existsById(credentialId)) {
            throw new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Credential not found.");
        }
        return historyRepository.findByCredentialIdOrderByOccurredAtDesc(credentialId).stream()
                .map(this::toHistoryResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<CredentialHistoryResponse> listCurrentOrgCredentialHistory(UUID credentialId, ActorContext actor) {
        requireOrgServiceManager(actor);
        ProviderEntity provider = resolveProviderEntity(actor.organizationId());
        CredentialEntity existing = credentialRepository.findById(credentialId)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Credential not found."));
        if (existing.getOwnerType() != CredentialTargetScope.ORGANIZATION
                || !existing.getOwnerId().equals(provider.getId())) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "Credential does not belong to organization.");
        }
        return historyRepository.findByCredentialIdOrderByOccurredAtDesc(credentialId).stream()
                .map(this::toHistoryResponse)
                .toList();
    }

    @Transactional
    public CredentialResponse verifyCredential(
            UUID credentialId, CredentialStatus decision, String reason, String adminUserId) {
        if (decision == null || decision == CredentialStatus.PENDING) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED, "Decision must be VERIFIED, REJECTED, or REVOKED.");
        }
        CredentialEntity cred = credentialRepository.findById(credentialId)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Credential not found."));
        List<CredentialDocumentEntity> docs = documentRepository.findByCredentialIdOrderByCreatedAtAsc(cred.getId());
        List<CategoryRequirementEntity> linkedReqs = requirementRepository
                .findByCredentialTypeId(cred.getCredentialType().getId());
        Instant now = clock.instant();

        if (decision == CredentialStatus.VERIFIED) {
            if (docs.isEmpty()) {
                throw new DomainException(
                        CommonErrorCode.VALIDATION_FAILED,
                        "Không thể duyệt hồ sơ chưa có tài liệu minh chứng.");
            }
            boolean expiryRequired = linkedReqs.stream().anyMatch(CategoryRequirementEntity::isRequiresExpiry);
            if (expiryRequired && cred.getExpiresAt() == null) {
                throw new DomainException(
                        CommonErrorCode.VALIDATION_FAILED,
                        "Chứng chỉ này yêu cầu ngày hết hạn trước khi được duyệt.");
            }
            if (cred.getExpiresAt() != null && !cred.getExpiresAt().isAfter(now)) {
                throw new DomainException(
                        CommonErrorCode.VALIDATION_FAILED,
                        "Chứng chỉ đã hết hạn, không thể duyệt.");
            }
        } else {
            if (reason == null || reason.isBlank()) {
                throw new DomainException(
                        CommonErrorCode.VALIDATION_FAILED,
                        "Vui lòng nhập lý do từ chối hoặc thu hồi.");
            }
        }

        cred.setStatus(decision);
        cred.setRejectionReason(decision == CredentialStatus.VERIFIED ? null : trimToNull(reason));
        cred.setVerifiedBy(adminUserId);
        cred.setVerifiedAt(now);
        cred.setUpdatedAt(now);
        cred.setUpdatedBy(adminUserId);
        CredentialEntity saved = credentialRepository.save(cred);

        recordHistory(saved, decision.name(), saved.getRejectionReason(), adminUserId, docs, now);

        if (decision == CredentialStatus.REJECTED || decision == CredentialStatus.REVOKED) {
            deactivateIneligibleActiveOfferings(saved.getOwnerId(), "CREDENTIAL_" + decision.name(), now);
        }
        return toCredentialResponse(saved, docs, linkedReqs, resolveCategoryCodesById(linkedReqs), now);
    }

    private boolean hasAuditHistory(CredentialEntity existing) {
        return existing.getStatus() != CredentialStatus.PENDING
                || existing.getVerifiedAt() != null
                || historyRepository.existsByCredentialIdAndEventTypeIn(existing.getId(), REVIEW_HISTORY_EVENTS);
    }

    private void recordHistory(
            CredentialEntity cred,
            String eventType,
            String reason,
            String actorId,
            List<CredentialDocumentEntity> docs,
            Instant occurredAt) {
        List<CredentialDocumentSummary> summaries = docs == null
                ? List.of()
                : docs.stream().map(CredentialDocumentSummary::from).toList();
        String docsJson;
        try {
            docsJson = objectMapper.writeValueAsString(summaries);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize credential history documents.", ex);
        }
        historyRepository.save(CredentialHistoryEntity.builder()
                .id(UUID.randomUUID())
                .credentialId(cred.getId())
                .ownerType(cred.getOwnerType())
                .ownerId(cred.getOwnerId())
                .credentialTypeId(cred.getCredentialType().getId())
                .eventType(eventType)
                .status(cred.getStatus())
                .certificateNumber(cred.getCertificateNumber())
                .issuedBy(cred.getIssuedBy())
                .issuedAt(cred.getIssuedAt())
                .expiresAt(cred.getExpiresAt())
                .reason(trimToNull(reason))
                .actorId(trimToNull(actorId))
                .documentsJson(docsJson)
                .occurredAt(occurredAt)
                .build());
    }

    private CredentialHistoryResponse toHistoryResponse(CredentialHistoryEntity h) {
        List<CredentialDocumentSummary> docs = parseHistoryDocuments(h.getDocumentsJson());
        return new CredentialHistoryResponse(
                h.getId(),
                h.getCredentialId(),
                h.getEventType(),
                h.getStatus(),
                h.getCertificateNumber(),
                h.getIssuedBy(),
                h.getIssuedAt(),
                h.getExpiresAt(),
                h.getReason(),
                h.getActorId(),
                docs,
                h.getOccurredAt());
    }

    private List<CredentialResponse> listCredentialsForOwner(UUID ownerId) {
        if (ownerId == null) {
            return List.of();
        }
        List<CredentialEntity> creds = credentialRepository
                .findByOwnerTypeAndOwnerIdOrderByUpdatedAtDescCreatedAtDesc(
                        CredentialTargetScope.ORGANIZATION, ownerId);
        if (creds.isEmpty()) {
            return List.of();
        }
        List<UUID> credIds = creds.stream().map(CredentialEntity::getId).toList();
        Map<UUID, List<CredentialDocumentEntity>> docsByCred = documentRepository
                .findByCredentialIdInOrderByCreatedAtAsc(credIds).stream()
                .collect(Collectors.groupingBy(CredentialDocumentEntity::getCredentialId));
        Map<UUID, List<CategoryRequirementEntity>> reqsByType = requirementRepository.findAll().stream()
                .collect(Collectors.groupingBy(r -> r.getCredentialType().getId()));
        Map<UUID, String> categoryCodes = resolveAllCategoryCodesById();
        Instant now = clock.instant();

        return creds.stream()
                .map(c -> {
                    List<CategoryRequirementEntity> linked = reqsByType.getOrDefault(c.getCredentialType().getId(), List.of());
                    return toCredentialResponse(
                            c, docsByCred.getOrDefault(c.getId(), List.of()), linked, categoryCodes, now);
                })
                .toList();
    }

    private void deactivateIneligibleActiveOfferings(UUID providerId, String reason, Instant now) {
        List<ServiceOffering> activeOfferings = offeringRepository.findByProviderIdAndActiveTrue(providerId);
        for (ServiceOffering offering : activeOfferings) {
            if (!eligibilityService.isEligible(providerId, offering.getCategory())) {
                offering.setActive(false);
                offeringRepository.save(offering);
                enqueueOfferingDeactivatedEvent(offering, reason, now);
            }
        }
    }

    private void enqueueOfferingDeactivatedEvent(ServiceOffering offering, String reason, Instant now) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("providerId", offering.getProviderId().toString());
        data.put("serviceOfferingId", offering.getId().toString());
        data.put("category", offering.getCategory());
        data.put("reason", reason);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString());
        envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.OFFERING_DEACTIVATED);
        envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
        envelope.put(DomainEventContracts.FIELD_PRODUCER, "provider-service");
        envelope.put(DomainEventContracts.FIELD_DATA, data);
        try {
            outboxRepository.save(ProviderOutboxEventEntity.builder()
                    .id(UUID.randomUUID())
                    .aggregateType("ServiceOffering")
                    .aggregateId(offering.getId())
                    .eventType(DomainEventContracts.OFFERING_DEACTIVATED)
                    .routingKey(DomainEventContracts.OFFERING_DEACTIVATED)
                    .payloadJson(objectMapper.writeValueAsString(envelope))
                    .status(EntityStatus.PENDING.name())
                    .retryCount(0)
                    .nextAttemptAt(now)
                    .createdAt(now)
                    .build());
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize offering deactivated event.", ex);
        }
    }

    private List<CredentialDocumentInput> normalizeDocumentInputs(UpsertCredentialRequest req) {
        if (req.documents() != null && !req.documents().isEmpty()) {
            List<CredentialDocumentInput> cleaned = req.documents().stream()
                    .filter(Objects::nonNull)
                    .filter(d -> d.mediaId() != null || (d.objectKey() != null && !d.objectKey().isBlank()))
                    .toList();
            if (!cleaned.isEmpty()) {
                return cleaned;
            }
        }
        String rawRefs = trimToNull(req.evidenceRefs());
        if (rawRefs == null || "[]".equals(rawRefs)) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(rawRefs);
            if (!root.isArray()) {
                return List.of();
            }
            List<CredentialDocumentInput> parsed = new ArrayList<>();
            for (JsonNode item : root) {
                UUID mediaId = parseUuidOrNull(jsonTextOrNull(item, "mediaId"));
                String objectKey = jsonTextOrNull(item, "objectKey");
                if (mediaId == null && objectKey == null) {
                    continue;
                }
                Long fileSize = jsonLongOrNull(item, "sizeBytes");
                if (fileSize == null) {
                    fileSize = jsonLongOrNull(item, "fileSize");
                }
                String mimeType = jsonTextOrNull(item, "mimeType");
                if (mimeType == null) {
                    mimeType = jsonTextOrNull(item, "contentType");
                }
                parsed.add(new CredentialDocumentInput(
                        mediaId,
                        objectKey,
                        jsonTextOrNull(item, "bucket"),
                        jsonTextOrNull(item, "fileName"),
                        mimeType,
                        fileSize));
            }
            return parsed;
        } catch (Exception ex) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Định dạng evidenceRefs không hợp lệ: " + ex.getClass().getSimpleName() + " - " + ex.getMessage());
        }
    }

    private CredentialResponse toCredentialResponse(
            CredentialEntity e,
            List<CredentialDocumentEntity> docs,
            List<CategoryRequirementEntity> linkedReqs,
            Map<UUID, String> categoryCodesById,
            Instant now) {
        boolean expiryRequired = linkedReqs.stream().anyMatch(CategoryRequirementEntity::isRequiresExpiry);
        EffectiveRequirementStatus effective = QualificationEligibilityService.resolveEffectiveStatus(
                e, expiryRequired, now);
        if (effective == EffectiveRequirementStatus.VERIFIED && docs.isEmpty()) {
            effective = EffectiveRequirementStatus.MISSING;
        }
        List<String> catCodes = linkedReqs.stream()
                .map(r -> categoryCodesById.get(r.getCategoryId()))
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        return new CredentialResponse(
                e.getId(),
                e.getOwnerType(),
                e.getOwnerId(),
                e.getCredentialType().getId(),
                e.getCredentialType().getCode(),
                e.getCredentialType().getName(),
                e.getCertificateNumber(),
                e.getIssuedBy(),
                e.getIssuedAt(),
                e.getExpiresAt(),
                e.getStatus(),
                effective,
                e.getRejectionReason(),
                e.getVerifiedBy(),
                e.getVerifiedAt(),
                catCodes,
                docs.stream().map(CredentialDocumentSummary::from).toList(),
                e.getCreatedAt(),
                e.getUpdatedAt());
    }

    private CredentialTypeResponse toTypeResponse(CredentialTypeEntity t, long linkedCount) {
        return new CredentialTypeResponse(
                t.getId(),
                t.getCode(),
                t.getName(),
                t.getDescription(),
                t.getDefaultTargetScope(),
                t.isDefaultRequiresExpiry(),
                t.isActive(),
                linkedCount,
                t.getCreatedAt(),
                t.getUpdatedAt());
    }

    private Map<UUID, String> resolveCategoryCodesById(List<CategoryRequirementEntity> reqs) {
        Set<UUID> catIds = reqs.stream().map(CategoryRequirementEntity::getCategoryId).collect(Collectors.toSet());
        if (catIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, String> map = new HashMap<>();
        categoryRepository.findAllById(catIds).forEach(c -> map.put(c.getId(), c.getCode()));
        return map;
    }

    private Map<UUID, String> resolveAllCategoryCodesById() {
        Map<UUID, String> map = new HashMap<>();
        categoryRepository.findAll().forEach(c -> map.put(c.getId(), c.getCode()));
        return map;
    }

    private ProviderEntity resolveProviderEntity(UUID providerOrOrgId) {
        return providerRepository.findById(providerOrOrgId)
                .or(() -> providerRepository.findByOrganizationId(providerOrOrgId))
                .orElseThrow(() -> new DomainException(ProviderErrorCode.PROVIDER_NOT_FOUND));
    }

    private UUID resolveProviderId(UUID providerOrOrgId) {
        if (providerOrOrgId == null) {
            return null;
        }
        return providerRepository.findById(providerOrOrgId)
                .or(() -> providerRepository.findByOrganizationId(providerOrOrgId))
                .map(ProviderEntity::getId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.PROVIDER_NOT_FOUND));
    }

    public static void requireOrgServiceManager(ActorContext actor) {
        if (actor == null || actor.mode() != AccessMode.ORGANIZATION || actor.organizationId() == null) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "Organization context is required.");
        }
        if (!actor.hasOrgPermission(RbacConstants.PERM_SERVICE_MANAGE)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "Missing service manage permission.");
        }
    }

    private static UUID parseUuidOrNull(String raw) {
        String trimmed = trimToNull(raw);
        if (trimmed == null) {
            return null;
        }
        try {
            return UUID.fromString(trimmed);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String validateRequiredText(String raw, int maxLen, String fieldName) {
        String trimmed = trimToNull(raw);
        if (trimmed == null || trimmed.length() > maxLen) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    fieldName + " must be between 1 and " + maxLen + " characters.");
        }
        return trimmed;
    }

    private static String validateOptionalText(String raw, int maxLen, String fieldName) {
        String trimmed = trimToNull(raw);
        if (trimmed != null && trimmed.length() > maxLen) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    fieldName + " must not exceed " + maxLen + " characters.");
        }
        return trimmed;
    }

    private static Long jsonLongOrNull(JsonNode node, String fieldName) {
        if (node == null || !node.hasNonNull(fieldName)) {
            return null;
        }
        JsonNode child = node.get(fieldName);
        return child != null && child.isNumber() ? child.asLong() : null;
    }

    private static String jsonTextOrNull(JsonNode node, String fieldName) {
        if (node == null || !node.hasNonNull(fieldName)) {
            return null;
        }
        JsonNode child = node.get(fieldName);
        if (child == null || !child.isString()) {
            return null;
        }
        return trimToNull(child.asString());
    }

    private record ResolvedDocPlan(
            UUID newMediaIdToReserve,
            CredentialDocumentEntity resolvedEntityTemplate) {}

    private record ResolvedSubmissionDocuments(
            List<ResolvedDocPlan> plannedDocs,
            List<UUID> addedMediaIds,
            List<UUID> nextMediaIds,
            Set<UUID> reviewedMediaIds) {}

    private ResolvedSubmissionDocuments resolveSubmissionDocuments(
            UUID credId,
            ProviderEntity provider,
            ActorContext actor,
            List<CredentialDocumentInput> normalizedDocs,
            List<CredentialDocumentEntity> previousDocs,
            List<CredentialHistoryEntity> historyEntries) {
        Map<UUID, CredentialDocumentEntity> currentByMediaId = new HashMap<>();
        Map<String, CredentialDocumentEntity> currentByObjectKey = new HashMap<>();
        for (CredentialDocumentEntity doc : previousDocs) {
            if (doc.getMediaId() != null) {
                currentByMediaId.putIfAbsent(doc.getMediaId(), doc);
            } else if (trimToNull(doc.getObjectKey()) != null) {
                currentByObjectKey.putIfAbsent(doc.getObjectKey().trim(), doc);
            }
        }

        Set<UUID> reviewedMediaIds = new HashSet<>();
        Map<UUID, CredentialDocumentSummary> reviewedByMediaId = new LinkedHashMap<>();
        Map<String, CredentialDocumentSummary> reviewedByObjectKey = new LinkedHashMap<>();
        for (CredentialHistoryEntity h : historyEntries) {
            if (!REVIEW_HISTORY_EVENTS.contains(h.getEventType())) {
                continue;
            }
            for (CredentialDocumentSummary sum : parseHistoryDocuments(h.getDocumentsJson())) {
                if (sum.mediaId() != null) {
                    reviewedMediaIds.add(sum.mediaId());
                    reviewedByMediaId.putIfAbsent(sum.mediaId(), sum);
                } else if (trimToNull(sum.objectKey()) != null) {
                    reviewedByObjectKey.putIfAbsent(sum.objectKey().trim(), sum);
                }
            }
        }

        UUID orgId = Objects.requireNonNullElse(provider.getOrganizationId(), actor.organizationId());
        OrganizationEntity org = orgId != null ? organizationRepository.findById(orgId).orElse(null) : null;
        Map<String, CredentialDocumentInput> trustedOrgIdentityByKey = resolveTrustedOrgIdentityRefsByKey(org);

        List<UUID> historyMediaToValidate = new ArrayList<>();
        Set<UUID> seenMediaIds = new LinkedHashSet<>();
        Set<String> seenLegacyKeys = new LinkedHashSet<>();
        List<ResolvedDocPlan> interimPlans = new ArrayList<>();
        List<UUID> addedMediaIds = new ArrayList<>();
        List<UUID> nextMediaIds = new ArrayList<>();

        for (CredentialDocumentInput input : normalizedDocs) {
            UUID effectiveMediaId = input.mediaId();
            String rawKey = trimToNull(input.objectKey());

            // Prevent stripping mediaId off an org identity ref in order to bypass Media Service.
            if (effectiveMediaId == null && rawKey != null) {
                CredentialDocumentInput orgEntry = trustedOrgIdentityByKey.get(rawKey);
                if (orgEntry != null && orgEntry.mediaId() != null) {
                    effectiveMediaId = orgEntry.mediaId();
                }
            }

            if (effectiveMediaId != null) {
                if (!seenMediaIds.add(effectiveMediaId)) {
                    continue;
                }
                nextMediaIds.add(effectiveMediaId);
                CredentialDocumentEntity currentDoc = currentByMediaId.get(effectiveMediaId);
                if (currentDoc != null) {
                    interimPlans.add(new ResolvedDocPlan(null, cloneDocumentFields(credId, currentDoc)));
                    continue;
                }
                CredentialDocumentSummary reviewedDoc = reviewedByMediaId.get(effectiveMediaId);
                if (reviewedDoc != null) {
                    historyMediaToValidate.add(effectiveMediaId);
                    interimPlans.add(new ResolvedDocPlan(null, CredentialDocumentEntity.builder()
                            .credentialId(credId)
                            .mediaId(effectiveMediaId)
                            .fileName(reviewedDoc.fileName())
                            .objectKey(reviewedDoc.objectKey())
                            .bucket(reviewedDoc.bucket())
                            .contentType(reviewedDoc.contentType())
                            .fileSize(reviewedDoc.fileSize())
                            .build()));
                    continue;
                }
                addedMediaIds.add(effectiveMediaId);
                interimPlans.add(new ResolvedDocPlan(effectiveMediaId, null));
                continue;
            }

            if (rawKey == null) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Tài liệu minh chứng không hợp lệ.");
            }
            if (!seenLegacyKeys.add(rawKey)) {
                continue;
            }
            CredentialDocumentEntity currentLegacy = currentByObjectKey.get(rawKey);
            if (currentLegacy != null) {
                interimPlans.add(new ResolvedDocPlan(null, cloneDocumentFields(credId, currentLegacy)));
                continue;
            }
            CredentialDocumentSummary reviewedLegacy = reviewedByObjectKey.get(rawKey);
            if (reviewedLegacy != null) {
                interimPlans.add(new ResolvedDocPlan(null, CredentialDocumentEntity.builder()
                        .credentialId(credId)
                        .objectKey(reviewedLegacy.objectKey())
                        .bucket(reviewedLegacy.bucket())
                        .fileName(reviewedLegacy.fileName())
                        .contentType(reviewedLegacy.contentType())
                        .fileSize(reviewedLegacy.fileSize())
                        .build()));
                continue;
            }
            CredentialDocumentInput trustedOrgDoc = trustedOrgIdentityByKey.get(rawKey);
            if (trustedOrgDoc != null) {
                interimPlans.add(new ResolvedDocPlan(null, CredentialDocumentEntity.builder()
                        .credentialId(credId)
                        .objectKey(trustedOrgDoc.objectKey())
                        .bucket(trustedOrgDoc.bucket())
                        .fileName(trustedOrgDoc.fileName())
                        .contentType(trustedOrgDoc.contentType())
                        .fileSize(trustedOrgDoc.fileSize())
                        .build()));
                continue;
            }
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Tài liệu minh chứng mới bắt buộc phải tải lên qua Media Service (thiếu mediaId hợp lệ).");
        }

        if (!historyMediaToValidate.isEmpty()) {
            Map<UUID, AuthoritativeMediaItem> batchById = validateAndIndexHistoryMedia(
                    credId, org, historyMediaToValidate);
            for (int i = 0; i < interimPlans.size(); i++) {
                ResolvedDocPlan plan = interimPlans.get(i);
                CredentialDocumentEntity tpl = plan.resolvedEntityTemplate();
                if (plan.newMediaIdToReserve() == null && tpl != null && tpl.getMediaId() != null) {
                    AuthoritativeMediaItem authoritative = batchById.get(tpl.getMediaId());
                    if (authoritative != null) {
                        interimPlans.set(i, new ResolvedDocPlan(null, CredentialDocumentEntity.builder()
                                .credentialId(credId)
                                .mediaId(authoritative.mediaId())
                                .objectKey(authoritative.objectKey())
                                .bucket(authoritative.bucket())
                                .fileName(deriveFileName(
                                        authoritative.fileName() != null ? authoritative.fileName() : tpl.getFileName(),
                                        authoritative.objectKey()))
                                .contentType(authoritative.contentType() != null
                                        ? authoritative.contentType()
                                        : tpl.getContentType())
                                .fileSize(authoritative.fileSize() != null
                                        ? authoritative.fileSize()
                                        : tpl.getFileSize())
                                .build()));
                    }
                }
            }
        }

        return new ResolvedSubmissionDocuments(interimPlans, addedMediaIds, nextMediaIds, reviewedMediaIds);
    }

    private Map<UUID, AuthoritativeMediaItem> validateAndIndexHistoryMedia(
            UUID credId, OrganizationEntity org, List<UUID> historyMediaIds) {
        List<AuthoritativeMediaItem> items = mediaAdapter.getMediaBatch(historyMediaIds);
        Map<UUID, AuthoritativeMediaItem> byId = new HashMap<>();
        if (items != null) {
            for (AuthoritativeMediaItem item : items) {
                byId.put(item.mediaId(), item);
            }
        }
        UUID expectedOrgId = org != null ? org.getId() : null;
        for (UUID mediaId : historyMediaIds) {
            AuthoritativeMediaItem item = byId.get(mediaId);
            if (item == null) {
                throw new DomainException(
                        CommonErrorCode.RESOURCE_NOT_FOUND,
                        "Tài liệu lịch sử chứng chỉ không tồn tại trên Media Service.");
            }
            if (!MediaPurpose.PRIVATE_DOCUMENT.name().equals(item.purpose())) {
                throw new DomainException(
                        CommonErrorCode.VALIDATION_FAILED,
                        "Media " + mediaId + " không đúng mục đích PRIVATE_DOCUMENT.");
            }
            if (item.status() == null || !REUSABLE_MEDIA_STATUSES.contains(item.status())) {
                throw new DomainException(
                        CommonErrorCode.CONFLICT,
                        "Media lịch sử " + mediaId + " không còn hiệu lực tái sử dụng (status=" + item.status() + ").");
            }
            if (expectedOrgId != null && item.organizationId() != null
                    && !expectedOrgId.equals(item.organizationId())) {
                throw new DomainException(
                        CommonErrorCode.RESOURCE_FORBIDDEN,
                        "Media lịch sử " + mediaId + " thuộc về tổ chức khác.");
            }
            if (item.organizationId() == null && !isOwnedByOrgMember(org, item.uploaderUserId())) {
                throw new DomainException(
                        CommonErrorCode.RESOURCE_FORBIDDEN,
                        "Không thể xác minh quyền sở hữu tổ chức cho media lịch sử " + mediaId + ".");
            }
            if (item.ownerService() != null && !ProviderMediaAdapter.SERVICE_NAME.equals(item.ownerService())) {
                throw new DomainException(
                        CommonErrorCode.RESOURCE_FORBIDDEN,
                        "Media lịch sử " + mediaId + " không thuộc provider-service.");
            }
            if (item.ownerEntityId() != null && !credId.toString().equals(item.ownerEntityId())) {
                throw new DomainException(
                        CommonErrorCode.RESOURCE_FORBIDDEN,
                        "Media " + mediaId + " thuộc về hồ sơ chứng chỉ khác.");
            }
        }
        return byId;
    }

    private Map<UUID, AuthoritativeMediaItem> indexMediaItemsById(
            List<UUID> requestedIds, List<AuthoritativeMediaItem> reservedItems) {
        Map<UUID, AuthoritativeMediaItem> map = new HashMap<>();
        if (reservedItems != null) {
            for (AuthoritativeMediaItem item : reservedItems) {
                map.put(item.mediaId(), item);
            }
        }
        for (UUID mediaId : requestedIds) {
            if (!map.containsKey(mediaId)) {
                throw new DomainException(
                        CommonErrorCode.MEMBERSHIP_UNAVAILABLE,
                        "Media service did not return authoritative metadata for reserved media " + mediaId + ".");
            }
        }
        return map;
    }

    private List<CredentialDocumentEntity> buildCredentialDocumentEntities(
            UUID credId,
            String actorUserId,
            Instant now,
            List<ResolvedDocPlan> plans,
            Map<UUID, AuthoritativeMediaItem> reservedByMediaId) {
        List<CredentialDocumentEntity> result = new ArrayList<>(plans.size());
        for (ResolvedDocPlan plan : plans) {
            if (plan.newMediaIdToReserve() != null) {
                AuthoritativeMediaItem media = reservedByMediaId.get(plan.newMediaIdToReserve());
                result.add(CredentialDocumentEntity.builder()
                        .id(UUID.randomUUID())
                        .credentialId(credId)
                        .mediaId(media.mediaId())
                        .objectKey(media.objectKey())
                        .bucket(media.bucket())
                        .fileName(deriveFileName(media.fileName(), media.objectKey()))
                        .contentType(media.contentType())
                        .fileSize(media.fileSize())
                        .uploadedBy(actorUserId)
                        .createdAt(now)
                        .build());
            } else {
                CredentialDocumentEntity tpl = plan.resolvedEntityTemplate();
                result.add(CredentialDocumentEntity.builder()
                        .id(UUID.randomUUID())
                        .credentialId(credId)
                        .mediaId(tpl.getMediaId())
                        .objectKey(tpl.getObjectKey())
                        .bucket(tpl.getBucket())
                        .fileName(tpl.getFileName())
                        .contentType(tpl.getContentType())
                        .fileSize(tpl.getFileSize())
                        .uploadedBy(actorUserId)
                        .createdAt(now)
                        .build());
            }
        }
        return result;
    }

    private Map<String, CredentialDocumentInput> resolveTrustedOrgIdentityRefsByKey(OrganizationEntity org) {
        if (org == null
                || org.getStatus() != OrganizationStatus.APPROVED
                || !org.isIdentityVerified()) {
            return Map.of();
        }
        String rawRefs = trimToNull(org.getIdentityEvidenceRefs());
        if (rawRefs == null || "[]".equals(rawRefs)) {
            return Map.of();
        }
        Map<String, CredentialDocumentInput> byKey = new LinkedHashMap<>();
        try {
            JsonNode root = objectMapper.readTree(rawRefs);
            Iterable<JsonNode> nodes = root.isArray()
                    ? root
                    : (root.isObject() ? List.of(root) : List.of());
            for (JsonNode item : nodes) {
                if (!item.isObject()) {
                    continue;
                }
                String objectKey = jsonTextOrNull(item, "objectKey");
                if (objectKey == null || !OrganizationDomainService.isSafeEvidenceObjectKey(objectKey)) {
                    continue;
                }
                if (!isOwnedOrganizationKey(org, objectKey)) {
                    continue;
                }
                String docType = jsonTextOrNull(item, "documentType");
                if (docType != null && !ALLOWED_IDENTITY_DOC_TYPES.contains(docType.toUpperCase(Locale.ROOT))) {
                    continue;
                }
                UUID mediaId = parseUuidOrNull(jsonTextOrNull(item, "mediaId"));
                if (mediaId == null) {
                    mediaId = parseUuidOrNull(jsonTextOrNull(item, "uploadId"));
                }
                String bucket = trimToNull(jsonTextOrNull(item, "bucket"));
                if (mediaId == null && bucket == null) {
                    bucket = DEFAULT_LEGACY_EVIDENCE_BUCKET;
                }
                Long fileSize = jsonLongOrNull(item, "sizeBytes");
                if (fileSize == null) {
                    fileSize = jsonLongOrNull(item, "fileSize");
                }
                String contentType = jsonTextOrNull(item, "mimeType");
                if (contentType == null) {
                    contentType = jsonTextOrNull(item, "contentType");
                }
                String fileName = deriveFileName(jsonTextOrNull(item, "fileName"), objectKey);
                byKey.putIfAbsent(objectKey, new CredentialDocumentInput(
                        mediaId, objectKey, bucket, fileName, contentType, fileSize));
            }
        } catch (Exception ignored) {
            return Map.of();
        }
        return byKey;
    }

    private boolean isOwnedOrganizationKey(OrganizationEntity org, String objectKey) {
        if (org == null || objectKey == null || !objectKey.startsWith("organizations/")) {
            return false;
        }
        if (objectKey.startsWith("organizations/" + sanitizePrefix(org.getOwnerUserId()) + "/")) {
            return true;
        }
        return organizationMemberRepository.findByOrganizationIdOrderByJoinedAtAsc(org.getId()).stream()
                .filter(m -> EntityStatus.ACTIVE.name().equalsIgnoreCase(m.getStatus()))
                .anyMatch(m -> objectKey.startsWith("organizations/" + sanitizePrefix(m.getUserId()) + "/"));
    }

    private boolean isOwnedByOrgMember(OrganizationEntity org, String userId) {
        if (org == null || userId == null || userId.isBlank()) {
            return false;
        }
        if (userId.equals(org.getOwnerUserId())) {
            return true;
        }
        return organizationMemberRepository.findByOrganizationIdAndUserId(org.getId(), userId)
                .map(m -> EntityStatus.ACTIVE.name().equalsIgnoreCase(m.getStatus()))
                .orElse(false);
    }

    private List<CredentialDocumentSummary> parseHistoryDocuments(String documentsJson) {
        if (documentsJson == null || documentsJson.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(documentsJson, new TypeReference<>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static CredentialDocumentEntity cloneDocumentFields(UUID credId, CredentialDocumentEntity src) {
        return CredentialDocumentEntity.builder()
                .credentialId(credId)
                .mediaId(src.getMediaId())
                .objectKey(src.getObjectKey())
                .bucket(src.getBucket())
                .fileName(src.getFileName())
                .contentType(src.getContentType())
                .fileSize(src.getFileSize())
                .build();
    }

    private static String deriveFileName(String preferredName, String objectKey) {
        String clean = trimToNull(preferredName);
        if (clean != null) {
            return clean.length() <= 255 ? clean : clean.substring(0, 255);
        }
        if (objectKey != null && !objectKey.isBlank()) {
            int slash = objectKey.lastIndexOf('/');
            String tail = trimToNull(slash >= 0 ? objectKey.substring(slash + 1) : objectKey);
            if (tail != null) {
                return tail.length() <= 255 ? tail : tail.substring(0, 255);
            }
        }
        return "credential-document";
    }

    private static String sanitizePrefix(String userId) {
        return (userId == null || userId.isBlank())
                ? "anonymous"
                : userId.replaceAll("[^a-zA-Z0-9_-]", "_");
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
