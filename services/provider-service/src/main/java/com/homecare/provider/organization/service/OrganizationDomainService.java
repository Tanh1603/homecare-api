package com.homecare.provider.organization.service;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.OrgRolePermissionMapper;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.common.web.EtagSupport;
import com.homecare.common.web.PageResponse;
import com.homecare.provider.entity.CredentialDocumentEntity;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialHistoryEntity;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.exception.ProviderErrorCode;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.organization.dto.OrganizationDtos.AddMemberRequest;
import com.homecare.provider.organization.dto.OrganizationDtos.MyOrganizationMembershipResponse;
import com.homecare.provider.organization.dto.OrganizationDtos.OrganizationMemberResponse;
import com.homecare.provider.organization.dto.OrganizationDtos.OrganizationResponse;
import com.homecare.provider.organization.dto.OrganizationDtos.RegisterOrganizationRequest;
import com.homecare.provider.organization.dto.OrganizationDtos.ResubmitOrganizationRequest;
import com.homecare.provider.organization.dto.OrganizationDtos.UpdateOrganizationRequest;
import com.homecare.provider.organization.entity.LegalEntityType;
import com.homecare.provider.organization.entity.OrganizationAppealEntity;
import com.homecare.provider.organization.entity.OrganizationEnforcementEntity;
import com.homecare.provider.organization.entity.OrganizationEntity;
import com.homecare.provider.organization.entity.OrganizationMemberEntity;
import com.homecare.provider.organization.entity.OrganizationStatus;
import com.homecare.provider.organization.entity.OrganizationType;
import com.homecare.provider.organization.entity.OrgRole;
import com.homecare.provider.organization.entity.ProviderOutboxEventEntity;
import com.homecare.provider.organization.repository.MerchantInstallAffiliationRepository;
import com.homecare.provider.organization.repository.OrganizationAppealRepository;
import com.homecare.provider.organization.repository.OrganizationEnforcementRepository;
import com.homecare.provider.organization.repository.OrganizationMemberRepository;
import com.homecare.provider.organization.repository.OrganizationRepository;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.organization.security.OrgContext;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialHistoryRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.TechnicianRepository;
import com.homecare.provider.service.PlatformGovernanceService;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class OrganizationDomainService {

    public static final String EXCHANGE = DomainEventContracts.EXCHANGE;
    public static final String EVT_APPROVED = DomainEventContracts.ORG_APPROVED;
    public static final String EVT_REJECTED = DomainEventContracts.ORG_REJECTED;
    public static final String EVT_UPDATED = DomainEventContracts.ORG_UPDATED;
    public static final String EVT_SUSPENDED = DomainEventContracts.ORG_SUSPENDED;
    public static final String EVT_BANNED = DomainEventContracts.ORG_BANNED;
    public static final String EVT_MEMBER_CHANGED = DomainEventContracts.ORG_MEMBER_CHANGED;

    private final OrganizationRepository organizationRepository;
    private final OrganizationMemberRepository memberRepository;
    private final OrganizationEnforcementRepository enforcementRepository;
    private final OrganizationAppealRepository appealRepository;
    private final MerchantInstallAffiliationRepository affiliationRepository;
    private final ProviderOutboxEventRepository outboxRepository;
    private final ProviderRepository providerRepository;
    private final CredentialRepository credentialRepository;
    private final CredentialDocumentRepository credentialDocumentRepository;
    private final CredentialHistoryRepository credentialHistoryRepository;
    private final TechnicianRepository technicianRepository;
    private final SupabaseRoleClient supabaseRoleClient;
    private final PlatformGovernanceService governanceService;
    private final ProviderMediaAdapter mediaAdapter;
    private final ObjectMapper objectMapper;

    private static final Pattern VN_PHONE_PATTERN =
            Pattern.compile("^(0|\\+84)(2\\d{8,9}|[35789]\\d{8})$");
    private static final Pattern COMPANY_TAX_CODE_PATTERN =
            Pattern.compile("^\\d{10}$");
    private static final Pattern HOUSEHOLD_PERSONAL_ID_PATTERN =
            Pattern.compile("^\\d{12}$");
    private static final Pattern INDIVIDUAL_TAX_OR_ID_PATTERN =
            Pattern.compile("^(\\d{10}|\\d{12})$");
    private static final Pattern SAFE_EVIDENCE_OBJECT_KEY_PATTERN =
            Pattern.compile("^organizations/[a-zA-Z0-9_-]+/[a-zA-Z0-9._-]+$");

    public static boolean isSafeEvidenceObjectKey(String objectKey) {
        return objectKey != null
                && !objectKey.contains("..")
                && SAFE_EVIDENCE_OBJECT_KEY_PATTERN.matcher(objectKey).matches();
    }

    @Transactional
    public OrganizationResponse registerOrganization(String userId, RegisterOrganizationRequest req) {
        if (organizationRepository.existsByOwnerUserIdAndStatus(userId, OrganizationStatus.BANNED)) {
            throw new DomainException(CommonErrorCode.OPERATION_FORBIDDEN,
                    "Permanently banned organization owners cannot register a new organization.");
        }
        ValidatedSubmissionFields validated = validateSubmissionFields(
                req.legalEntityType(),
                req.taxCode(),
                req.phone(),
                req.identityEvidenceRefs());
        Instant now = Instant.now();
        UUID orgId = UUID.randomUUID();

        OrganizationEntity org = organizationRepository.save(OrganizationEntity.builder()
                .id(orgId)
                .name(req.name().trim())
                .type(req.type())
                .legalEntityType(req.legalEntityType())
                .status(OrganizationStatus.PENDING)
                .resubmitCount(0)
                .identityVerified(false)
                .identityEvidenceRefs(validated.identityEvidenceRefs())
                .taxCode(validated.taxCode())
                .phone(validated.phone())
                .city(req.city().trim())
                .address(req.address() != null ? req.address().trim() : null)
                .description(req.description() != null ? req.description().trim() : null)
                .ownerUserId(userId)
                .createdAt(now)
                .updatedAt(now)
                .build());

        memberRepository.save(OrganizationMemberEntity.builder()
                .id(UUID.randomUUID())
                .organizationId(orgId)
                .userId(userId)
                .role(OrgRole.ORG_OWNER)
                .status(EntityStatus.ACTIVE.name())
                .joinedAt(now)
                .createdAt(now)
                .build());

        mediaAdapter.reserveAndEnqueueAttached(
                userId, orgId, MediaPurpose.PRIVATE_DOCUMENT, "ORGANIZATION", orgId, validated.identityEvidenceRefs(), now);

        return toOrgResponse(org);
    }

    @Transactional
    public OrganizationResponse resubmitOrganization(
            UUID orgId, String userId, String ifMatch, ResubmitOrganizationRequest req) {
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (!org.getOwnerUserId().equals(userId)) {
            throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN,
                    "Only the organization owner can resubmit a rejected organization.");
        }
        if (org.getStatus() != OrganizationStatus.REJECTED) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "Only REJECTED organizations can be resubmitted.");
        }
        if (ifMatch != null && !ifMatch.isBlank()) {
            EtagSupport.verifyIfMatch(ifMatch, org.getVersion());
        }
        int maxResubmit = governanceService.getOrganizationMaxResubmitCount();
        if (org.getResubmitCount() >= maxResubmit) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "Maximum resubmission limit (" + maxResubmit + ") reached.");
        }
        ValidatedSubmissionFields validated = validateSubmissionFields(
                req.legalEntityType(),
                req.taxCode(),
                req.phone(),
                req.identityEvidenceRefs());
        org.setName(req.name().trim());
        org.setLegalEntityType(req.legalEntityType());
        org.setTaxCode(validated.taxCode());
        org.setPhone(validated.phone());
        org.setCity(req.city().trim());
        org.setAddress(req.address() != null ? req.address().trim() : null);
        org.setDescription(req.description() != null ? req.description().trim() : null);
        org.setIdentityEvidenceRefs(validated.identityEvidenceRefs());
        org.setStatus(OrganizationStatus.PENDING);
        org.setResubmitCount(org.getResubmitCount() + 1);
        Instant now = Instant.now();
        org.setUpdatedAt(now);
        mediaAdapter.reserveAndEnqueueAttached(
                userId, orgId, MediaPurpose.PRIVATE_DOCUMENT, "ORGANIZATION", orgId, validated.identityEvidenceRefs(), now);
        return toOrgResponse(organizationRepository.save(org));
    }

    private ValidatedSubmissionFields validateSubmissionFields(
            LegalEntityType legalEntityType,
            String rawTaxCode,
            String rawPhone,
            String rawIdentityEvidenceRefs) {
        if (legalEntityType == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Legal entity type is required.");
        }
        if (rawIdentityEvidenceRefs == null || rawIdentityEvidenceRefs.isBlank()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Identity evidence documents are required.");
        }
        String normalizedPhone = normalizeAndValidatePhone(rawPhone);
        String normalizedTaxCode = validateTaxCodeForLegalEntity(legalEntityType, rawTaxCode);
        return new ValidatedSubmissionFields(
                normalizedTaxCode,
                normalizedPhone,
                rawIdentityEvidenceRefs.trim());
    }

    private static String normalizeAndValidatePhone(String rawPhone) {
        String normalizedPhone = rawPhone == null ? "" : rawPhone.replaceAll("[\\s.-]+", "");
        if (!VN_PHONE_PATTERN.matcher(normalizedPhone).matches()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Phone number must be a valid Vietnamese phone number.");
        }
        return normalizedPhone;
    }

    private static String validateTaxCodeForLegalEntity(LegalEntityType legalEntityType, String rawTaxCode) {
        String trimmedTaxCode = rawTaxCode == null ? "" : rawTaxCode.trim();
        return switch (legalEntityType) {
            case COMPANY -> {
                if (!COMPANY_TAX_CODE_PATTERN.matcher(trimmedTaxCode).matches()) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "COMPANY requires a 10-digit enterprise tax code.");
                }
                yield trimmedTaxCode;
            }
            case HOUSEHOLD_BUSINESS -> {
                if (!HOUSEHOLD_PERSONAL_ID_PATTERN.matcher(trimmedTaxCode).matches()) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "HOUSEHOLD_BUSINESS requires a 12-digit personal identification number.");
                }
                yield trimmedTaxCode;
            }
            case INDIVIDUAL -> {
                if (trimmedTaxCode.isEmpty()) {
                    yield null;
                }
                if (INDIVIDUAL_TAX_OR_ID_PATTERN.matcher(trimmedTaxCode).matches()) {
                    yield trimmedTaxCode;
                }
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "INDIVIDUAL taxCode/personal identification must be 10 or 12 digits when provided.");
            }
        };
    }

    private record ValidatedSubmissionFields(
            String taxCode,
            String phone,
            String identityEvidenceRefs) {
    }

    @Transactional(readOnly = true)
    public PageResponse<MyOrganizationMembershipResponse> listMyOrganizationsPage(String userId, int page, int size) {
        return slicePage(listMyOrganizations(userId), page, size);
    }

    @Transactional(readOnly = true)
    public PageResponse<OrganizationResponse> listAllForAdminPage(OrganizationStatus statusFilter, int page, int size) {
        return listAllForAdminPage(statusFilter, null, null, null, null, page, size);
    }

    @Transactional(readOnly = true)
    public PageResponse<OrganizationResponse> listAllForAdminPage(
            OrganizationStatus statusFilter,
            LegalEntityType legalEntityType,
            String search,
            String sortBy,
            String sortDir,
            int page,
            int size) {
        PageResponse.validate(page, size);
        String searchPattern = (search == null || search.isBlank())
                ? null
                : "%" + search.trim().toLowerCase(Locale.ROOT) + "%";
        String sortField = resolveOrganizationSortField(sortBy);
        Sort.Direction direction = "asc".equalsIgnoreCase(sortDir) ? Sort.Direction.ASC : Sort.Direction.DESC;
        Page<OrganizationEntity> result = organizationRepository.searchForAdmin(
                statusFilter,
                legalEntityType,
                searchPattern,
                PageRequest.of(page - 1, size, Sort.by(direction, sortField)));
        List<OrganizationResponse> items = result.getContent().stream().map(this::toOrgResponse).toList();
        return PageResponse.of(items, page, size, result.getTotalElements());
    }

    private static String resolveOrganizationSortField(String sortBy) {
        if (sortBy == null || sortBy.isBlank()) {
            return "createdAt";
        }
        return switch (sortBy.trim()) {
            case "name" -> "name";
            case "status" -> "status";
            case "city" -> "city";
            case "createdAt" -> "createdAt";
            default -> "createdAt";
        };
    }

    public PageResponse<OrganizationMemberResponse> listMembersPage(UUID orgId, int page, int size) {
        PageResponse.validate(page, size);
        List<OrganizationMemberEntity> active = memberRepository.findByOrganizationIdOrderByJoinedAtAsc(orgId)
                .stream()
                .filter(m -> EntityStatus.ACTIVE.name().equalsIgnoreCase(m.getStatus()))
                .toList();
        if (active.isEmpty()) {
            return PageResponse.of(List.of(), page, size, 0L);
        }
        int from = Math.min((page - 1) * size, active.size());
        int to = Math.min(from + size, active.size());
        List<OrganizationMemberEntity> slice = active.subList(from, to);
        Map<String, SupabaseRoleClient.ProfileSummary> profiles = supabaseRoleClient.fetchProfilesBatch(
                slice.stream().map(OrganizationMemberEntity::getUserId).toList());
        List<OrganizationMemberResponse> items = slice.stream()
                .map(m -> toMemberResponse(m, profiles.get(m.getUserId())))
                .toList();
        return PageResponse.of(items, page, size, active.size());
    }

    private static <T> PageResponse<T> slicePage(List<T> all, int page, int size) {
        PageResponse.validate(page, size);
        int from = Math.min((page - 1) * size, all.size());
        int to = Math.min(from + size, all.size());
        return PageResponse.of(all.subList(from, to), page, size, all.size());
    }

    @Transactional(readOnly = true)
    public List<MyOrganizationMembershipResponse> listMyOrganizations(String userId) {
        List<OrganizationMemberEntity> memberships = memberRepository.findByUserIdAndStatus(userId, EntityStatus.ACTIVE.name());
        if (memberships.isEmpty()) {
            return List.of();
        }
        Map<UUID, OrganizationEntity> orgsById = new LinkedHashMap<>();
        organizationRepository.findAllById(
                memberships.stream().map(OrganizationMemberEntity::getOrganizationId).toList())
                .forEach(o -> orgsById.put(o.getId(), o));

        return memberships.stream()
                .filter(m -> orgsById.containsKey(m.getOrganizationId()))
                .map(m -> {
                    OrganizationEntity org = orgsById.get(m.getOrganizationId());
                    return new MyOrganizationMembershipResponse(
                            org.getId(),
                            org.getName(),
                            org.getType(),
                            org.getLegalEntityType(),
                            org.getStatus(),
                            org.getRejectReason(),
                            m.getRole(),
                            m.getStatus(),
                            m.getJoinedAt());
                })
                .toList();
    }

    @Transactional(readOnly = true)
    public OrganizationResponse getOrganizationDetail(UUID orgId, String userId, boolean isAdmin) {
        return toOrgResponse(loadAuthorizedOrganization(orgId, userId, isAdmin));
    }

    /**
     * Authorizes read access for a non-mediaId evidence object key and returns the server-stored bucket
     * associated with that evidence (or {@code null} to use the default evidence bucket for uncommitted
     * caller upload prefixes). Never accepts or trusts a client-supplied bucket.
     */
    @Transactional(readOnly = true)
    public String resolveAuthorizedEvidenceBucket(UUID orgId, String userId, boolean isAdmin, String objectKey) {
        if (!isSafeEvidenceObjectKey(objectKey)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Invalid evidence object key.");
        }
        AuthorizedOrgMember authorized = loadAuthorizedOrgMember(orgId, userId, isAdmin);
        OrganizationEntity org = authorized.org();
        EvidenceMatch identityMatch = findObjectKeyMatch(org.getIdentityEvidenceRefs(), objectKey);
        if (identityMatch.matched() && isOwnedOrganizationObjectKey(org, objectKey)) {
            return identityMatch.bucket();
        }
        EvidenceMatch credentialMatch = findCredentialObjectKeyMatch(orgId, objectKey);
        if (credentialMatch.matched()) {
            boolean allowed = credentialMatch.technicianScoped()
                    ? (authorized.canManageServices() || authorized.canManageTechnicians())
                    : authorized.canManageServices();
            if (!allowed) {
                throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN,
                        "Service management permission is required to access credential evidence.");
            }
            return credentialMatch.bucket();
        }
        String safeCallerPrefix = "organizations/" + sanitizeUserPrefix(userId) + "/";
        if (!isAdmin && objectKey.startsWith(safeCallerPrefix)) {
            return null;
        }
        String safeOwnerPrefix = "organizations/" + sanitizeUserPrefix(org.getOwnerUserId()) + "/";
        if (isAdmin && objectKey.startsWith(safeOwnerPrefix)) {
            return null;
        }
        throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN,
                "Evidence object does not belong to this organization.");
    }

    @Transactional(readOnly = true)
    public void assertEvidenceMediaAuthorized(UUID orgId, String userId, boolean isAdmin, UUID mediaId) {
        AuthorizedOrgMember authorized = loadAuthorizedOrgMember(orgId, userId, isAdmin);
        OrganizationEntity org = authorized.org();
        String target = mediaId.toString();
        if (containsMediaId(org.getIdentityEvidenceRefs(), target)) {
            return;
        }
        EvidenceMatch mediaMatch = matchesCredentialEvidence(orgId, target);
        if (mediaMatch.matched()) {
            boolean allowed = mediaMatch.technicianScoped()
                    ? (authorized.canManageServices() || authorized.canManageTechnicians())
                    : authorized.canManageServices();
            if (!allowed) {
                throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN,
                        "Service management permission is required to access credential evidence.");
            }
            return;
        }
        throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN,
                "Evidence media does not belong to this organization.");
    }

    @Transactional(readOnly = true)
    public void assertEvidenceDeletable(UUID orgId, String userId, boolean isAdmin, String objectKey) {
        AuthorizedOrgMember authorized = loadAuthorizedOrgMember(orgId, userId, isAdmin);
        if (!authorized.canManageOrganization()) {
            throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN,
                    "Organization management permission is required to delete evidence.");
        }
        resolveAuthorizedEvidenceBucket(orgId, userId, isAdmin, objectKey);
        OrganizationEntity org = authorized.org();
        if (findObjectKeyMatch(org.getIdentityEvidenceRefs(), objectKey).matched()
                || isImmutableCredentialEvidence(orgId, objectKey)) {
            throw new DomainException(CommonErrorCode.OPERATION_FORBIDDEN,
                    "Attached verification evidence is immutable and cannot be deleted.");
        }
    }

    private EvidenceMatch findCredentialObjectKeyMatch(UUID orgId, String objectKey) {
        return providerRepository.findByOrganizationId(orgId)
                .map(provider -> {
                    EvidenceScopeData scopeData = loadEvidenceScopeData(provider);
                    for (CredentialEntity cred : scopeData.allCreds()) {
                        for (CredentialDocumentEntity doc : scopeData.docsByCred().getOrDefault(cred.getId(), List.of())) {
                            if (objectKey.equals(doc.getObjectKey())) {
                                return new EvidenceMatch(
                                        true,
                                        trimToNull(doc.getBucket()),
                                        cred.getOwnerType() == CredentialTargetScope.TECHNICIAN);
                            }
                        }
                    }
                    for (CredentialHistoryEntity h : scopeData.allHistory()) {
                        EvidenceMatch match = findObjectKeyMatch(h.getDocumentsJson(), objectKey);
                        if (match.matched()) {
                            return new EvidenceMatch(
                                    true,
                                    match.bucket(),
                                    h.getOwnerType() == CredentialTargetScope.TECHNICIAN);
                        }
                    }
                    return EvidenceMatch.NONE;
                })
                .orElse(EvidenceMatch.NONE);
    }

    private EvidenceMatch matchesCredentialEvidence(UUID orgId, String targetMediaId) {
        return providerRepository.findByOrganizationId(orgId)
                .map(provider -> {
                    EvidenceScopeData scopeData = loadEvidenceScopeData(provider);
                    for (CredentialEntity cred : scopeData.allCreds()) {
                        for (CredentialDocumentEntity doc : scopeData.docsByCred().getOrDefault(cred.getId(), List.of())) {
                            if (targetMediaId.equals(doc.getMediaId() != null ? doc.getMediaId().toString() : null)) {
                                return new EvidenceMatch(
                                        true,
                                        trimToNull(doc.getBucket()),
                                        cred.getOwnerType() == CredentialTargetScope.TECHNICIAN);
                            }
                        }
                    }
                    for (CredentialHistoryEntity h : scopeData.allHistory()) {
                        if (containsMediaId(h.getDocumentsJson(), targetMediaId)) {
                            return new EvidenceMatch(
                                    true,
                                    null,
                                    h.getOwnerType() == CredentialTargetScope.TECHNICIAN);
                        }
                    }
                    return EvidenceMatch.NONE;
                })
                .orElse(EvidenceMatch.NONE);
    }

    private boolean isImmutableCredentialEvidence(UUID orgId, String objectKey) {
        return providerRepository.findByOrganizationId(orgId)
                .map(provider -> {
                    EvidenceScopeData scopeData = loadEvidenceScopeData(provider);
                    for (CredentialEntity cred : scopeData.allCreds()) {
                        if (cred.getStatus() != CredentialStatus.PENDING || cred.getVerifiedAt() != null) {
                            for (CredentialDocumentEntity doc : scopeData.docsByCred().getOrDefault(cred.getId(), List.of())) {
                                if (objectKey.equals(doc.getObjectKey())) {
                                    return true;
                                }
                            }
                        }
                    }
                    return scopeData.allHistory().stream()
                            .filter(h -> Set.of("VERIFIED", "REJECTED", "REVOKED").contains(h.getEventType()))
                            .anyMatch(h -> findObjectKeyMatch(h.getDocumentsJson(), objectKey).matched());
                })
                .orElse(false);
    }

    private record EvidenceScopeData(
            List<CredentialEntity> allCreds,
            Map<UUID, List<CredentialDocumentEntity>> docsByCred,
            List<CredentialHistoryEntity> allHistory) {}

    private EvidenceScopeData loadEvidenceScopeData(ProviderEntity provider) {
        List<CredentialEntity> orgCreds = credentialRepository
                .findByOwnerTypeAndOwnerIdOrderByUpdatedAtDescCreatedAtDesc(
                        CredentialTargetScope.ORGANIZATION, provider.getId());
        List<UUID> techIds = technicianRepository.findByProviderIdOrderByCreatedAtAsc(provider.getId()).stream()
                .map(Technician::getId)
                .toList();
        List<CredentialEntity> techCreds = techIds.isEmpty()
                ? List.of()
                : credentialRepository.findByOwnerTypeAndOwnerIdInOrderByUpdatedAtDescCreatedAtDesc(
                        CredentialTargetScope.TECHNICIAN, techIds);

        List<CredentialEntity> allCreds = new java.util.ArrayList<>(orgCreds.size() + techCreds.size());
        allCreds.addAll(orgCreds);
        allCreds.addAll(techCreds);

        List<UUID> credIds = allCreds.stream().map(CredentialEntity::getId).toList();
        Map<UUID, List<CredentialDocumentEntity>> docsByCred = credIds.isEmpty()
                ? Map.of()
                : credentialDocumentRepository.findByCredentialIdInOrderByCreatedAtAsc(credIds).stream()
                        .collect(java.util.stream.Collectors.groupingBy(CredentialDocumentEntity::getCredentialId));

        List<CredentialHistoryEntity> orgHistory = credentialHistoryRepository
                .findByOwnerTypeAndOwnerIdOrderByOccurredAtDesc(CredentialTargetScope.ORGANIZATION, provider.getId());
        List<CredentialHistoryEntity> techHistory = techIds.isEmpty()
                ? List.of()
                : credentialHistoryRepository.findByOwnerTypeAndOwnerIdInOrderByOccurredAtDesc(
                        CredentialTargetScope.TECHNICIAN, techIds);
        List<CredentialHistoryEntity> allHistory = new java.util.ArrayList<>(orgHistory.size() + techHistory.size());
        allHistory.addAll(orgHistory);
        allHistory.addAll(techHistory);
        return new EvidenceScopeData(allCreds, docsByCred, allHistory);
    }

    private OrganizationEntity loadAuthorizedOrganization(UUID orgId, String userId, boolean isAdmin) {
        return loadAuthorizedOrgMember(orgId, userId, isAdmin).org();
    }

    private AuthorizedOrgMember loadAuthorizedOrgMember(UUID orgId, String userId, boolean isAdmin) {
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (isAdmin) {
            return new AuthorizedOrgMember(org, true, null);
        }
        OrganizationMemberEntity member = memberRepository.findByOrganizationIdAndUserId(orgId, userId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORG_MEMBERSHIP_REQUIRED));
        if (!EntityStatus.ACTIVE.name().equalsIgnoreCase(member.getStatus())) {
            throw new DomainException(ProviderErrorCode.ORG_MEMBERSHIP_REQUIRED);
        }
        if (member.getRole() == OrgRole.ORG_TECHNICIAN) {
            throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN,
                    "Technicians cannot access organization management or evidence endpoints.");
        }
        return new AuthorizedOrgMember(org, false, member.getRole());
    }

    private record AuthorizedOrgMember(OrganizationEntity org, boolean isAdmin, OrgRole role) {
        boolean canManageServices() {
            return isAdmin || (role != null
                    && OrgRolePermissionMapper.permissionsFor(role.name()).contains(RbacConstants.PERM_SERVICE_MANAGE));
        }

        boolean canManageTechnicians() {
            return isAdmin || (role != null
                    && OrgRolePermissionMapper.permissionsFor(role.name()).contains(RbacConstants.PERM_TECHNICIAN_MANAGE));
        }

        boolean canManageOrganization() {
            return isAdmin || (role != null
                    && OrgRolePermissionMapper.permissionsFor(role.name()).contains(RbacConstants.PERM_ORGANIZATION_MANAGE));
        }
    }

    private boolean isOwnedOrganizationObjectKey(OrganizationEntity org, String objectKey) {
        if (objectKey == null || !objectKey.startsWith("organizations/")) {
            return true;
        }
        if (objectKey.startsWith("organizations/" + sanitizeUserPrefix(org.getOwnerUserId()) + "/")) {
            return true;
        }
        return memberRepository.findByOrganizationIdOrderByJoinedAtAsc(org.getId()).stream()
                .filter(m -> EntityStatus.ACTIVE.name().equalsIgnoreCase(m.getStatus()))
                .anyMatch(m -> objectKey.startsWith("organizations/" + sanitizeUserPrefix(m.getUserId()) + "/"));
    }

    private EvidenceMatch findObjectKeyMatch(String refs, String objectKey) {
        if (refs == null || refs.isBlank() || objectKey == null || objectKey.isBlank()) {
            return EvidenceMatch.NONE;
        }
        String trimmed = refs.trim();
        if (trimmed.equals(objectKey)) {
            return new EvidenceMatch(true, null);
        }
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            try {
                JsonNode root = objectMapper.readTree(trimmed);
                if (root.isObject()) {
                    if (objectKey.equals(jsonText(root, "objectKey"))) {
                        return new EvidenceMatch(true, jsonText(root, "bucket"));
                    }
                    return EvidenceMatch.NONE;
                }
                if (root.isArray()) {
                    for (JsonNode item : root) {
                        if (item.isString() && objectKey.equals(trimToNull(item.asString()))) {
                            return new EvidenceMatch(true, null);
                        }
                        if (item.isObject() && objectKey.equals(jsonText(item, "objectKey"))) {
                            return new EvidenceMatch(true, jsonText(item, "bucket"));
                        }
                    }
                    return EvidenceMatch.NONE;
                }
            } catch (Exception ignored) {
                return EvidenceMatch.NONE;
            }
        }
        for (String part : trimmed.split(",")) {
            if (objectKey.equals(part.trim())) {
                return new EvidenceMatch(true, null);
            }
        }
        return EvidenceMatch.NONE;
    }

    private boolean containsMediaId(String refs, String targetMediaId) {
        if (refs == null || refs.isBlank() || targetMediaId == null || targetMediaId.isBlank()) {
            return false;
        }
        String trimmed = refs.trim();
        if (trimmed.equals(targetMediaId)) {
            return true;
        }
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            try {
                JsonNode root = objectMapper.readTree(trimmed);
                if (root.isObject()) {
                    return targetMediaId.equals(jsonText(root, "mediaId"))
                            || targetMediaId.equals(jsonText(root, "uploadId"));
                }
                if (root.isArray()) {
                    for (JsonNode item : root) {
                        if (item.isObject()
                                && (targetMediaId.equals(jsonText(item, "mediaId"))
                                        || targetMediaId.equals(jsonText(item, "uploadId")))) {
                            return true;
                        }
                    }
                    return false;
                }
            } catch (Exception ignored) {
                return false;
            }
        }
        return false;
    }

    private static String jsonText(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        JsonNode child = node.get(field);
        return child != null && child.isString() ? trimToNull(child.asString()) : null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private record EvidenceMatch(boolean matched, String bucket, boolean technicianScoped) {
        private static final EvidenceMatch NONE = new EvidenceMatch(false, null, false);

        EvidenceMatch(boolean matched, String bucket) {
            this(matched, bucket, false);
        }
    }

    private static String sanitizeUserPrefix(String userId) {
        return (userId == null || userId.isBlank())
                ? "anonymous"
                : userId.replaceAll("[^a-zA-Z0-9_-]", "_");
    }

    @Transactional(readOnly = true)
    public List<OrganizationResponse> listAllForAdmin(OrganizationStatus statusFilter) {
        List<OrganizationEntity> list = statusFilter != null
                ? organizationRepository.findByStatusOrderByCreatedAtDesc(statusFilter)
                : organizationRepository.findAllByOrderByCreatedAtDesc();
        return list.stream().map(this::toOrgResponse).toList();
    }

    @Transactional
    public OrganizationResponse approveOrganization(UUID orgId, String adminUserId) {
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (org.getStatus() == OrganizationStatus.APPROVED) {
            providerRepository.findByOrganizationId(orgId).ifPresent(provider -> {
                provider.setStatus(EntityStatus.ACTIVE.name());
                providerRepository.save(provider);
            });
            return toOrgResponse(org);
        }
        if (org.getStatus() == OrganizationStatus.REJECTED
                || org.getStatus() == OrganizationStatus.BANNED
                || org.getStatus() == OrganizationStatus.SUSPENDED) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE);
        }

        Instant now = Instant.now();
        org.setStatus(OrganizationStatus.APPROVED);
        org.setIdentityVerified(true);
        org.setIdentityVerifiedBy(adminUserId);
        org.setIdentityVerifiedAt(now);
        org.setRejectReason(null);
        org.setUpdatedAt(now);
        OrganizationEntity saved = organizationRepository.save(org);

        if (saved.getType() == OrganizationType.SERVICE || saved.getType() == OrganizationType.BOTH) {
            if (!providerRepository.existsByOrganizationId(saved.getId())) {
                providerRepository.save(ProviderEntity.builder()
                        .id(saved.getId())
                        .organizationId(saved.getId())
                        .ownerProfileId(saved.getOwnerUserId())
                        .name(saved.getName())
                        .description(saved.getDescription())
                        .city(saved.getCity())
                        .phone(saved.getPhone())
                        .ratingAvg(0.0)
                        .status(EntityStatus.ACTIVE.name())
                        .createdAt(now)
                        .build());
            } else {
                providerRepository.findByOrganizationId(saved.getId()).ifPresent(provider -> {
                    provider.setStatus(EntityStatus.ACTIVE.name());
                    providerRepository.save(provider);
                });
            }
        }

        List<String> activeMemberIds = memberRepository.findByOrganizationIdOrderByJoinedAtAsc(orgId)
                .stream()
                .filter(m -> EntityStatus.ACTIVE.name().equalsIgnoreCase(m.getStatus()))
                .map(OrganizationMemberEntity::getUserId)
                .toList();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("organizationId", saved.getId().toString());
        data.put("name", saved.getName());
        data.put("type", saved.getType().name());
        if (saved.getLegalEntityType() != null) {
            data.put("legalEntityType", saved.getLegalEntityType().name());
        }
        data.put("ownerUserId", saved.getOwnerUserId());
        data.put("city", saved.getCity());
        data.put("phone", saved.getPhone());
        data.put("approvedBy", adminUserId);
        data.put("affectedUserIds", activeMemberIds);

        enqueueOutbox(saved.getId(), EVT_APPROVED, data, now);
        return toOrgResponse(saved);
    }

    @Transactional
    public OrganizationResponse rejectOrganization(UUID orgId, String reason) {
        return rejectOrganization(orgId, reason, "ADMIN");
    }

    @Transactional
    public OrganizationResponse rejectOrganization(UUID orgId, String reason, String adminUserId) {
        if (reason == null || reason.isBlank()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Rejection reason is required.");
        }
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (org.getStatus() != OrganizationStatus.PENDING) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "Only PENDING organizations can be rejected.");
        }
        Instant now = Instant.now();
        String trimmedReason = reason.trim();
        org.setStatus(OrganizationStatus.REJECTED);
        org.setRejectReason(trimmedReason);
        org.setUpdatedAt(now);
        OrganizationEntity saved = organizationRepository.save(org);

        String effectiveAdmin = (adminUserId != null && !adminUserId.isBlank()) ? adminUserId : "ADMIN";
        enforcementRepository.save(OrganizationEnforcementEntity.builder()
                .id(UUID.randomUUID())
                .organizationId(orgId)
                .actionType("REJECTED")
                .reason(trimmedReason)
                .issuedByAdmin(effectiveAdmin)
                .issuedAt(now)
                .build());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("organizationId", saved.getId().toString());
        data.put("name", saved.getName());
        data.put("ownerUserId", saved.getOwnerUserId());
        data.put("reason", trimmedReason);
        data.put("rejectedBy", effectiveAdmin);
        enqueueOutbox(saved.getId(), EVT_REJECTED, data, now);

        return toOrgResponse(saved);
    }

    @Transactional
    public OrganizationResponse suspendOrganization(UUID orgId) {
        return suspendOrganization(orgId, "Admin administrative suspension", null, false, "SYSTEM");
    }

    @Transactional
    public OrganizationResponse suspendOrganization(
            UUID orgId, String reason, String evidenceRefs, boolean safetyInterventionFlag, String adminUserId) {
        if (reason == null || reason.isBlank()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Suspension reason is required.");
        }
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (org.getStatus() == OrganizationStatus.SUSPENDED) {
            return toOrgResponse(org);
        }
        if (org.getStatus() != OrganizationStatus.APPROVED) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "Only APPROVED organizations can be suspended.");
        }

        Instant now = Instant.now();
        org.setStatus(OrganizationStatus.SUSPENDED);
        org.setUpdatedAt(now);
        OrganizationEntity saved = organizationRepository.save(org);

        providerRepository.findByOrganizationId(orgId).ifPresent(provider -> {
            provider.setStatus(EntityStatus.INACTIVE.name());
            providerRepository.save(provider);
        });

        enforcementRepository.save(OrganizationEnforcementEntity.builder()
                .id(UUID.randomUUID())
                .organizationId(orgId)
                .actionType("SUSPENDED")
                .reason(reason.trim())
                .evidenceRefs(evidenceRefs)
                .safetyInterventionFlag(safetyInterventionFlag)
                .issuedByAdmin(adminUserId)
                .issuedAt(now)
                .build());

        List<String> activeMemberIds = memberRepository.findByOrganizationIdOrderByJoinedAtAsc(orgId)
                .stream()
                .filter(m -> EntityStatus.ACTIVE.name().equalsIgnoreCase(m.getStatus()))
                .map(OrganizationMemberEntity::getUserId)
                .toList();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("organizationId", saved.getId().toString());
        data.put("providerId", saved.getId().toString());
        data.put("reason", reason.trim());
        data.put("safetyInterventionFlag", safetyInterventionFlag);
        data.put("affectedUserIds", activeMemberIds);

        enqueueOutbox(saved.getId(), EVT_SUSPENDED, data, now);
        return toOrgResponse(saved);
    }

    @Transactional
    public OrganizationResponse banOrganization(
            UUID orgId, String reason, String evidenceRefs, boolean safetyInterventionFlag, String adminUserId) {
        if (reason == null || reason.isBlank()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Ban reason is required.");
        }
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (org.getStatus() == OrganizationStatus.BANNED) {
            return toOrgResponse(org);
        }
        if (org.getStatus() != OrganizationStatus.APPROVED && org.getStatus() != OrganizationStatus.SUSPENDED) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "Only APPROVED or SUSPENDED organizations can be permanently banned.");
        }

        Instant now = Instant.now();
        org.setStatus(OrganizationStatus.BANNED);
        org.setUpdatedAt(now);
        OrganizationEntity saved = organizationRepository.save(org);

        providerRepository.findByOrganizationId(orgId).ifPresent(provider -> {
            provider.setStatus(EntityStatus.INACTIVE.name());
            providerRepository.save(provider);
        });

        enforcementRepository.save(OrganizationEnforcementEntity.builder()
                .id(UUID.randomUUID())
                .organizationId(orgId)
                .actionType("BANNED")
                .reason(reason.trim())
                .evidenceRefs(evidenceRefs)
                .safetyInterventionFlag(safetyInterventionFlag)
                .issuedByAdmin(adminUserId)
                .issuedAt(now)
                .build());

        List<String> activeMemberIds = memberRepository.findByOrganizationIdOrderByJoinedAtAsc(orgId)
                .stream()
                .filter(m -> EntityStatus.ACTIVE.name().equalsIgnoreCase(m.getStatus()))
                .map(OrganizationMemberEntity::getUserId)
                .toList();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("organizationId", saved.getId().toString());
        data.put("providerId", saved.getId().toString());
        data.put("reason", reason.trim());
        data.put("safetyInterventionFlag", safetyInterventionFlag);
        data.put("affectedUserIds", activeMemberIds);

        enqueueOutbox(saved.getId(), EVT_BANNED, data, now);
        return toOrgResponse(saved);
    }

    @Transactional
    public OrganizationAppealEntity submitAppeal(
            UUID orgId, String userId, UUID enforcementId, String appealReason, String evidenceRefs) {
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (!org.getOwnerUserId().equals(userId)) {
            throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN,
                    "Only ORG_OWNER can submit an enforcement appeal.");
        }
        if (appealReason == null || appealReason.isBlank()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Appeal reason is required.");
        }
        OrganizationEnforcementEntity enforcement = enforcementRepository.findById(enforcementId)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Enforcement record not found."));
        if (!enforcement.getOrganizationId().equals(orgId)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "Enforcement does not belong to this organization.");
        }
        Instant now = Instant.now();
        if (now.isAfter(enforcement.getIssuedAt().plusSeconds(14L * 86_400L))) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "Appeal window (14 calendar days) has expired.");
        }
        long existingCount = appealRepository.countByEnforcementId(enforcementId);
        boolean hasNewEvidence = evidenceRefs != null && !evidenceRefs.isBlank();
        if (existingCount >= 1 && !hasNewEvidence) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "Maximum 1 appeal per enforcement decision unless new evidence is attached.");
        }
        Instant slaDueAt = now.plusSeconds(7L * 86_400L); // 5 business days conservative calendar bound
        OrganizationAppealEntity saved = appealRepository.save(OrganizationAppealEntity.builder()
                .id(UUID.randomUUID())
                .organizationId(orgId)
                .enforcementId(enforcementId)
                .attemptNumber((int) existingCount + 1)
                .appealReason(appealReason.trim())
                .evidenceRefs(evidenceRefs)
                .submittedBy(userId)
                .submittedAt(now)
                .slaDueAt(slaDueAt)
                .status("SUBMITTED")
                .build());
        mediaAdapter.reserveAndEnqueueAttached(
                userId, orgId, MediaPurpose.PRIVATE_DOCUMENT, "ORGANIZATION_APPEAL", saved.getId(), evidenceRefs, now);
        return saved;
    }

    @Transactional
    public OrganizationAppealEntity resolveAppeal(
            UUID orgId, UUID appealId, boolean approved, String reviewNote, OrganizationStatus targetStatus, String adminUserId) {
        OrganizationAppealEntity appeal = appealRepository.findById(appealId)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Appeal not found."));
        if (!appeal.getOrganizationId().equals(orgId)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "Appeal does not belong to this organization.");
        }
        if (!"SUBMITTED".equals(appeal.getStatus())) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE, "Appeal is already resolved.");
        }
        OrganizationEnforcementEntity enforcement = enforcementRepository.findById(appeal.getEnforcementId())
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Enforcement record not found."));
        if (approved && "BANNED".equals(enforcement.getActionType())
                && adminUserId.equals(enforcement.getIssuedByAdmin())) {
            throw new DomainException(CommonErrorCode.OPERATION_FORBIDDEN,
                    "A permanent ban can only be reversed by a different Admin (D-25).");
        }
        Instant now = Instant.now();
        appeal.setStatus(approved ? "APPROVED" : "REJECTED");
        appeal.setReviewNote(reviewNote != null ? reviewNote.trim() : null);
        appeal.setReviewedByAdmin(adminUserId);
        appeal.setReviewedAt(now);
        OrganizationAppealEntity savedAppeal = appealRepository.save(appeal);

        if (approved) {
            OrganizationEntity org = organizationRepository.findById(orgId)
                    .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
            OrganizationStatus next = targetStatus != null ? targetStatus : OrganizationStatus.APPROVED;
            if (next != OrganizationStatus.APPROVED && next != OrganizationStatus.SUSPENDED) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Appeal targetStatus must be APPROVED or SUSPENDED.");
            }
            org.setStatus(next);
            org.setUpdatedAt(now);
            OrganizationEntity savedOrg = organizationRepository.save(org);
            if (next == OrganizationStatus.APPROVED) {
                providerRepository.findByOrganizationId(orgId).ifPresent(provider -> {
                    provider.setStatus(EntityStatus.ACTIVE.name());
                    providerRepository.save(provider);
                });
                List<String> activeMemberIds = memberRepository.findByOrganizationIdOrderByJoinedAtAsc(orgId)
                        .stream()
                        .filter(m -> EntityStatus.ACTIVE.name().equalsIgnoreCase(m.getStatus()))
                        .map(OrganizationMemberEntity::getUserId)
                        .toList();
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("organizationId", savedOrg.getId().toString());
                data.put("name", savedOrg.getName());
                data.put("type", savedOrg.getType().name());
                if (savedOrg.getLegalEntityType() != null) {
                    data.put("legalEntityType", savedOrg.getLegalEntityType().name());
                }
                data.put("ownerUserId", savedOrg.getOwnerUserId());
                data.put("city", savedOrg.getCity());
                data.put("phone", savedOrg.getPhone());
                data.put("approvedBy", adminUserId);
                data.put("appealRestored", true);
                data.put("affectedUserIds", activeMemberIds);
                enqueueOutbox(savedOrg.getId(), EVT_APPROVED, data, now);
            }
        }
        return savedAppeal;
    }

    @Transactional
    public OrganizationResponse reactivateOrganization(UUID orgId) {
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (org.getStatus() == OrganizationStatus.APPROVED) {
            return toOrgResponse(org);
        }
        if (org.getStatus() != OrganizationStatus.SUSPENDED) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "Only SUSPENDED organizations can be reactivated.");
        }

        Instant now = Instant.now();
        org.setStatus(OrganizationStatus.APPROVED);
        org.setRejectReason(null);
        org.setUpdatedAt(now);
        OrganizationEntity saved = organizationRepository.save(org);

        providerRepository.findByOrganizationId(orgId).ifPresent(provider -> {
            provider.setStatus(EntityStatus.ACTIVE.name());
            providerRepository.save(provider);
        });

        List<String> activeMemberIds = memberRepository.findByOrganizationIdOrderByJoinedAtAsc(orgId)
                .stream()
                .filter(m -> EntityStatus.ACTIVE.name().equalsIgnoreCase(m.getStatus()))
                .map(OrganizationMemberEntity::getUserId)
                .toList();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("organizationId", saved.getId().toString());
        data.put("type", saved.getType().name());
        if (saved.getLegalEntityType() != null) {
            data.put("legalEntityType", saved.getLegalEntityType().name());
        }
        data.put("name", saved.getName());
        data.put("city", saved.getCity());
        data.put("ownerUserId", saved.getOwnerUserId());
        data.put("affectedUserIds", activeMemberIds);

        enqueueOutbox(saved.getId(), EVT_APPROVED, data, now);
        return toOrgResponse(saved);
    }

    @Transactional
    public OrganizationResponse updateCurrentOrganization(UUID orgId, String ifMatch, UpdateOrganizationRequest req) {
        if (req.name() == null && req.phone() == null && req.city() == null
                && req.address() == null && req.description() == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "At least one field must be provided.");
        }
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (ifMatch != null && !ifMatch.isBlank()) {
            EtagSupport.verifyIfMatch(ifMatch, org.getVersion());
        }
        if (req.name() != null) org.setName(req.name().trim());
        if (req.phone() != null) org.setPhone(normalizeAndValidatePhone(req.phone()));
        if (req.city() != null) org.setCity(req.city().trim());
        if (req.address() != null) org.setAddress(req.address().trim());
        if (req.description() != null) org.setDescription(req.description().trim());

        Instant now = Instant.now();
        org.setUpdatedAt(now);
        OrganizationEntity saved = organizationRepository.saveAndFlush(org);

        if (saved.getType() == OrganizationType.SERVICE || saved.getType() == OrganizationType.BOTH) {
            providerRepository.findByOrganizationId(orgId).ifPresent(provider -> {
                provider.setName(saved.getName());
                provider.setPhone(saved.getPhone());
                provider.setCity(saved.getCity());
                provider.setDescription(saved.getDescription());
                providerRepository.save(provider);
            });
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("organizationId", saved.getId().toString());
        data.put("name", saved.getName());
        data.put("type", saved.getType().name());
        if (saved.getLegalEntityType() != null) {
            data.put("legalEntityType", saved.getLegalEntityType().name());
        }
        data.put("phone", saved.getPhone());
        data.put("city", saved.getCity());
        data.put("address", saved.getAddress());
        data.put("description", saved.getDescription());
        data.put("updatedAt", now.toString());
        enqueueOutbox(saved.getId(), EVT_UPDATED, data, now);
        return toOrgResponse(saved);
    }

    public List<OrganizationMemberResponse> listMembers(UUID orgId) {
        List<OrganizationMemberEntity> active = memberRepository.findByOrganizationIdOrderByJoinedAtAsc(orgId)
                .stream()
                .filter(m -> EntityStatus.ACTIVE.name().equalsIgnoreCase(m.getStatus()))
                .toList();
        if (active.isEmpty()) {
            return List.of();
        }
        Map<String, SupabaseRoleClient.ProfileSummary> profiles = supabaseRoleClient.fetchProfilesBatch(
                active.stream().map(OrganizationMemberEntity::getUserId).toList());
        return active.stream()
                .map(m -> toMemberResponse(m, profiles.get(m.getUserId())))
                .toList();
    }

    @Transactional
    public OrganizationMemberResponse addMember(UUID orgId, AddMemberRequest request) {
        if (request.role() == OrgRole.ORG_OWNER) {
            throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN, "Cannot assign ORG_OWNER role.");
        }
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (org.getLegalEntityType() == LegalEntityType.INDIVIDUAL) {
            long activeCount = memberRepository.countByOrganizationIdAndStatus(orgId, EntityStatus.ACTIVE.name());
            if (activeCount >= 1) {
                throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN,
                        "INDIVIDUAL organizations are capped at 1 active member. Upgrade to HOUSEHOLD_BUSINESS or COMPANY first.");
            }
        }
        Instant now = Instant.now();
        String targetUserId = request.userId().trim();
        if (request.role() == OrgRole.ORG_TECHNICIAN
                && memberRepository.existsByUserIdAndRoleAndStatus(
                        targetUserId, OrgRole.ORG_TECHNICIAN, EntityStatus.ACTIVE.name())) {
            throw new DomainException(ProviderErrorCode.MEMBER_ALREADY_EXISTS,
                    "User is already an active ORG_TECHNICIAN in another organization (1:1 limit in v0.1).");
        }
        OrganizationMemberEntity existing = memberRepository.findByOrganizationIdAndUserId(orgId, targetUserId)
                .orElse(null);

        OrganizationMemberEntity saved;
        if (existing != null) {
            if (EntityStatus.ACTIVE.name().equalsIgnoreCase(existing.getStatus())) {
                throw new DomainException(ProviderErrorCode.MEMBER_ALREADY_EXISTS);
            }
            existing.setRole(request.role());
            existing.setStatus(EntityStatus.ACTIVE.name());
            existing.setJoinedAt(now);
            saved = memberRepository.save(existing);
        } else {
            try {
                saved = memberRepository.saveAndFlush(OrganizationMemberEntity.builder()
                        .id(UUID.randomUUID())
                        .organizationId(orgId)
                        .userId(targetUserId)
                        .role(request.role())
                        .status(EntityStatus.ACTIVE.name())
                        .joinedAt(now)
                        .createdAt(now)
                        .build());
            } catch (DataIntegrityViolationException ex) {
                throw new DomainException(ProviderErrorCode.MEMBER_ALREADY_EXISTS);
            }
        }

        Map<String, Object> data = Map.of(
                "organizationId", orgId.toString(),
                "affectedUserIds", List.of(targetUserId));
        enqueueOutbox(orgId, EVT_MEMBER_CHANGED, data, now);
        return toMemberResponse(saved);
    }

    @Transactional
    public OrganizationMemberResponse updateMemberRole(UUID orgId, String targetUserId, OrgRole newRole) {
        if (newRole == OrgRole.ORG_OWNER) {
            throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN, "Cannot promote member to ORG_OWNER.");
        }
        OrgContext ctx =
                OrgContext.get();
        if (ctx != null && targetUserId.equals(ctx.userId())) {
            throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN, "Cannot modify your own organization role.");
        }
        OrganizationMemberEntity member = requireActiveModifiableMember(orgId, targetUserId);
        if (newRole == OrgRole.ORG_TECHNICIAN && member.getRole() != OrgRole.ORG_TECHNICIAN
                && memberRepository.existsByUserIdAndRoleAndStatus(
                        targetUserId, OrgRole.ORG_TECHNICIAN, EntityStatus.ACTIVE.name())) {
            throw new DomainException(ProviderErrorCode.MEMBER_ALREADY_EXISTS,
                    "User is already an active ORG_TECHNICIAN in another organization (1:1 limit in v0.1).");
        }
        member.setRole(newRole);
        OrganizationMemberEntity saved = memberRepository.save(member);
        Map<String, Object> data = Map.of(
                "organizationId", orgId.toString(),
                "affectedUserIds", List.of(targetUserId));
        enqueueOutbox(orgId, EVT_MEMBER_CHANGED, data, Instant.now());
        return toMemberResponse(saved);
    }

    @Transactional
    public OrganizationResponse requestLegalEntityUpgrade(
            UUID orgId, String userId, LegalEntityType targetType, String taxCode, String identityEvidenceRefs, String ifMatch) {
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (!org.getOwnerUserId().equals(userId)) {
            throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN, "Only ORG_OWNER can request a legal entity upgrade.");
        }
        if (org.getStatus() != OrganizationStatus.APPROVED || org.getLegalEntityType() != LegalEntityType.INDIVIDUAL) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "Only APPROVED INDIVIDUAL organizations can request a legal entity upgrade.");
        }
        if (targetType != LegalEntityType.HOUSEHOLD_BUSINESS && targetType != LegalEntityType.COMPANY) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Target legalEntityType must be HOUSEHOLD_BUSINESS or COMPANY.");
        }
        if (ifMatch != null && !ifMatch.isBlank()) {
            EtagSupport.verifyIfMatch(ifMatch, org.getVersion());
        }
        if (identityEvidenceRefs == null || identityEvidenceRefs.isBlank()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Updated identity evidence documents are required for legal entity upgrade.");
        }
        String validatedTaxCode = validateTaxCodeForLegalEntity(targetType, taxCode);
        org.setPendingLegalEntityUpgrade(targetType);
        org.setTaxCode(validatedTaxCode);
        org.setIdentityEvidenceRefs(identityEvidenceRefs.trim());
        Instant now = Instant.now();
        org.setUpdatedAt(now);
        mediaAdapter.reserveAndEnqueueAttached(
                userId, orgId, MediaPurpose.PRIVATE_DOCUMENT, "ORGANIZATION", orgId, identityEvidenceRefs, now);
        return toOrgResponse(organizationRepository.save(org));
    }

    @Transactional
    public OrganizationResponse approveLegalEntityUpgrade(UUID orgId, String adminUserId) {
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (org.getStatus() != OrganizationStatus.APPROVED) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "Only APPROVED organizations can complete a legal entity upgrade.");
        }
        LegalEntityType targetType = org.getPendingLegalEntityUpgrade();
        if (targetType == null) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "No pending legal entity upgrade on this organization.");
        }
        if (org.getIdentityEvidenceRefs() == null || org.getIdentityEvidenceRefs().isBlank()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Identity evidence documents are required to approve legal entity upgrade.");
        }
        org.setTaxCode(validateTaxCodeForLegalEntity(targetType, org.getTaxCode()));
        Instant now = Instant.now();
        org.setLegalEntityType(targetType);
        org.setPendingLegalEntityUpgrade(null);
        org.setUpdatedAt(now);
        OrganizationEntity saved = organizationRepository.save(org);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("organizationId", saved.getId().toString());
        data.put("name", saved.getName());
        data.put("type", saved.getType().name());
        data.put("legalEntityType", saved.getLegalEntityType().name());
        data.put("approvedBy", adminUserId);
        enqueueOutbox(saved.getId(), EVT_UPDATED, data, now);
        return toOrgResponse(saved);
    }

    @Transactional
    public OrganizationResponse requestTypeUpgrade(
            UUID orgId, String userId, OrganizationType targetType, String ifMatch) {
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (!org.getOwnerUserId().equals(userId)) {
            throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN,
                    "Only ORG_OWNER can request a capability type upgrade.");
        }
        if (org.getStatus() != OrganizationStatus.APPROVED) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "Only APPROVED organizations can request a capability upgrade.");
        }
        boolean validUpgrade = (org.getType() == OrganizationType.SERVICE
                && (targetType == OrganizationType.BOTH || targetType == OrganizationType.COMMERCE))
                || (org.getType() == OrganizationType.COMMERCE && targetType == OrganizationType.BOTH);
        if (!validUpgrade) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Invalid organization capability upgrade from " + org.getType() + " to " + targetType);
        }
        if (ifMatch != null && !ifMatch.isBlank()) {
            EtagSupport.verifyIfMatch(ifMatch, org.getVersion());
        }
        org.setPendingTypeUpgrade(targetType);
        org.setUpdatedAt(Instant.now());
        return toOrgResponse(organizationRepository.save(org));
    }

    @Transactional
    public OrganizationResponse approveTypeUpgrade(UUID orgId, String adminUserId) {
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (org.getStatus() != OrganizationStatus.APPROVED) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "Only APPROVED organizations can complete a capability upgrade.");
        }
        OrganizationType targetType = org.getPendingTypeUpgrade();
        if (targetType == null) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "No pending capability upgrade on this organization.");
        }
        Instant now = Instant.now();
        org.setType(targetType);
        org.setPendingTypeUpgrade(null);
        org.setUpdatedAt(now);
        OrganizationEntity saved = organizationRepository.save(org);

        if (saved.getType() == OrganizationType.SERVICE || saved.getType() == OrganizationType.BOTH) {
            if (!providerRepository.existsByOrganizationId(saved.getId())) {
                providerRepository.save(ProviderEntity.builder()
                        .id(saved.getId())
                        .organizationId(saved.getId())
                        .ownerProfileId(saved.getOwnerUserId())
                        .name(saved.getName())
                        .description(saved.getDescription())
                        .city(saved.getCity())
                        .phone(saved.getPhone())
                        .ratingAvg(0.0)
                        .status(EntityStatus.ACTIVE.name())
                        .createdAt(now)
                        .build());
            }
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("organizationId", saved.getId().toString());
        data.put("name", saved.getName());
        data.put("type", saved.getType().name());
        if (saved.getLegalEntityType() != null) {
            data.put("legalEntityType", saved.getLegalEntityType().name());
        }
        data.put("ownerUserId", saved.getOwnerUserId());
        data.put("city", saved.getCity());
        data.put("phone", saved.getPhone());
        data.put("approvedBy", adminUserId);
        enqueueOutbox(saved.getId(), EVT_UPDATED, data, now);
        return toOrgResponse(saved);
    }

    @Transactional
    public void handleOwnerUserSuspended(String userId, String reason, String adminUserId) {
        List<OrganizationEntity> ownedApproved = organizationRepository.findByOwnerUserIdAndStatus(
                userId, OrganizationStatus.APPROVED);
        for (OrganizationEntity org : ownedApproved) {
            boolean isIndividual = org.getLegalEntityType() == LegalEntityType.INDIVIDUAL;
            boolean hasOtherAdmin = memberRepository.existsByOrganizationIdAndRoleAndStatusAndUserIdNot(
                    org.getId(), OrgRole.ORG_ADMIN, EntityStatus.ACTIVE.name(), userId);
            if (isIndividual || !hasOtherAdmin) {
                suspendOrganization(org.getId(), "Owner suspended: " + reason, null, false, adminUserId);
            }
        }
    }

    @Transactional(readOnly = true)
    public Optional<UUID> verifyInstallAffiliation(UUID merchantOrgId, UUID installProviderId) {
        if (merchantOrgId == null || installProviderId == null) {
            return Optional.empty();
        }
        OrganizationEntity merchantOrg = organizationRepository.findById(merchantOrgId).orElse(null);
        if (merchantOrg == null || merchantOrg.getStatus() != OrganizationStatus.APPROVED
                || (merchantOrg.getType() != OrganizationType.COMMERCE
                        && merchantOrg.getType() != OrganizationType.BOTH)) {
            return Optional.empty();
        }
        return providerRepository.findById(installProviderId)
                .filter(p -> EntityStatus.ACTIVE.name().equalsIgnoreCase(p.getStatus()))
                .filter(p -> {
                    OrganizationEntity serviceOrg = organizationRepository.findById(p.getOrganizationId()).orElse(null);
                    if (serviceOrg == null || serviceOrg.getStatus() != OrganizationStatus.APPROVED) {
                        return false;
                    }
                    if (serviceOrg.getType() != OrganizationType.SERVICE
                            && serviceOrg.getType() != OrganizationType.BOTH) {
                        return false;
                    }
                    return p.getOrganizationId().equals(merchantOrgId)
                            || affiliationRepository.existsByMerchantOrgIdAndServiceOrgIdAndStatus(
                                    merchantOrgId, p.getOrganizationId(), EntityStatus.ACTIVE.name());
                })
                .map(ProviderEntity::getOrganizationId);
    }

    @Transactional
    public com.homecare.provider.organization.dto.OrganizationDtos.InstallAffiliationResponse createInstallAffiliation(
            UUID merchantOrgId, String actorUserId, boolean isAdmin, UUID serviceOrgId) {
        OrganizationEntity merchantOrg = organizationRepository.findById(merchantOrgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (!isAdmin && !merchantOrg.getOwnerUserId().equals(actorUserId)) {
            throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN,
                    "Only ORG_OWNER or Admin can manage installation affiliations.");
        }
        if (merchantOrg.getStatus() != OrganizationStatus.APPROVED
                || (merchantOrg.getType() != OrganizationType.COMMERCE
                        && merchantOrg.getType() != OrganizationType.BOTH)) {
            throw new DomainException(ProviderErrorCode.INVALID_ORGANIZATION_STATE,
                    "Only APPROVED COMMERCE or BOTH organizations can configure installation affiliations.");
        }
        OrganizationEntity serviceOrg = organizationRepository.findById(serviceOrgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (serviceOrg.getStatus() != OrganizationStatus.APPROVED
                || (serviceOrg.getType() != OrganizationType.SERVICE
                        && serviceOrg.getType() != OrganizationType.BOTH)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Affiliated installer must be an APPROVED SERVICE or BOTH organization.");
        }
        Instant now = Instant.now();
        var entity = affiliationRepository.findByMerchantOrgIdAndServiceOrgId(merchantOrgId, serviceOrgId)
                .map(existing -> {
                    existing.setStatus(EntityStatus.ACTIVE.name());
                    existing.setApprovedAt(now);
                    return existing;
                })
                .orElseGet(() -> com.homecare.provider.organization.entity.MerchantInstallAffiliationEntity.builder()
                        .id(UUID.randomUUID())
                        .merchantOrgId(merchantOrgId)
                        .serviceOrgId(serviceOrgId)
                        .status(EntityStatus.ACTIVE.name())
                        .createdBy(actorUserId)
                        .createdAt(now)
                        .approvedAt(now)
                        .build());
        var saved = affiliationRepository.save(entity);
        return new com.homecare.provider.organization.dto.OrganizationDtos.InstallAffiliationResponse(
                saved.getId(), saved.getMerchantOrgId(), saved.getServiceOrgId(), saved.getStatus(),
                saved.getCreatedAt(), saved.getApprovedAt());
    }

    @Transactional(readOnly = true)
    public List<com.homecare.provider.organization.dto.OrganizationDtos.InstallAffiliationResponse> listInstallAffiliations(
            UUID merchantOrgId, String actorUserId, boolean isAdmin) {
        OrganizationEntity merchantOrg = organizationRepository.findById(merchantOrgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        if (!isAdmin && !merchantOrg.getOwnerUserId().equals(actorUserId)) {
            throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN);
        }
        return affiliationRepository.findByMerchantOrgIdAndStatusOrderByCreatedAtDesc(
                        merchantOrgId, EntityStatus.ACTIVE.name())
                .stream()
                .map(e -> new com.homecare.provider.organization.dto.OrganizationDtos.InstallAffiliationResponse(
                        e.getId(), e.getMerchantOrgId(), e.getServiceOrgId(), e.getStatus(),
                        e.getCreatedAt(), e.getApprovedAt()))
                .toList();
    }

    @Transactional(readOnly = true)
    public UUID findOrganizationIdIfUserIsMemberOfProvider(UUID providerId, String userId) {
        return providerRepository.findById(providerId)
                .map(ProviderEntity::getOrganizationId)
                .filter(orgId -> memberRepository.findByOrganizationIdAndUserId(orgId, userId)
                        .map(m -> EntityStatus.ACTIVE.name().equalsIgnoreCase(m.getStatus()))
                        .orElse(false))
                .orElse(null);
    }

    @Transactional(readOnly = true)
    public List<String> listActiveStaffProfileIdsForProvider(UUID providerId) {
        return listActiveProviderMemberIds(providerId, role -> role != OrgRole.ORG_TECHNICIAN);
    }

    @Transactional(readOnly = true)
    public List<String> listActiveServiceManagerProfileIds(UUID providerId) {
        return listActiveProviderMemberIds(providerId, role -> role != null
                && OrgRolePermissionMapper.permissionsFor(role.name()).contains(RbacConstants.PERM_SERVICE_MANAGE));
    }

    private List<String> listActiveProviderMemberIds(
            UUID providerId,
            java.util.function.Predicate<OrgRole> rolePredicate) {
        if (providerId == null) {
            return List.of();
        }
        UUID orgId = providerRepository.findById(providerId)
                .map(ProviderEntity::getOrganizationId)
                .orElse(providerId);
        return memberRepository.findByOrganizationIdOrderByJoinedAtAsc(orgId).stream()
                .filter(m -> EntityStatus.ACTIVE.name().equalsIgnoreCase(m.getStatus()))
                .filter(m -> rolePredicate.test(m.getRole()))
                .map(OrganizationMemberEntity::getUserId)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
    }

    @Transactional
    public void removeMember(UUID orgId, String targetUserId) {
        OrganizationMemberEntity member = requireActiveModifiableMember(orgId, targetUserId);
        member.setStatus(EntityStatus.INACTIVE.name());
        memberRepository.save(member);

        Map<String, Object> data = Map.of(
                "organizationId", orgId.toString(),
                "affectedUserIds", List.of(targetUserId));
        enqueueOutbox(orgId, EVT_MEMBER_CHANGED, data, Instant.now());
    }

    private OrganizationMemberEntity requireActiveModifiableMember(UUID orgId, String targetUserId) {
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORGANIZATION_NOT_FOUND));
        OrganizationMemberEntity member = memberRepository.findByOrganizationIdAndUserId(orgId, targetUserId)
                .filter(m -> EntityStatus.ACTIVE.name().equalsIgnoreCase(m.getStatus()))
                .orElseThrow(() -> new DomainException(ProviderErrorCode.ORG_MEMBERSHIP_REQUIRED));
        if (org.getOwnerUserId().equals(targetUserId) || member.getRole() == OrgRole.ORG_OWNER) {
            throw new DomainException(ProviderErrorCode.ORG_ROLE_FORBIDDEN);
        }
        return member;
    }

    private void enqueueOutbox(UUID aggregateId, String eventType, Map<String, Object> data, Instant now) {
        UUID eventId = UUID.randomUUID();
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(DomainEventContracts.FIELD_EVENT_ID, eventId.toString());
        envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, eventType);
        envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
        envelope.put(DomainEventContracts.FIELD_PRODUCER, "provider-service");
        envelope.put(DomainEventContracts.FIELD_DATA, data);

        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize organization outbox event", e);
        }

        outboxRepository.save(ProviderOutboxEventEntity.builder()
                .id(eventId)
                .aggregateType("Organization")
                .aggregateId(aggregateId)
                .eventType(eventType)
                .routingKey(eventType)
                .payloadJson(json)
                .status(EntityStatus.PENDING.name())
                .retryCount(0)
                .nextAttemptAt(now)
                .createdAt(now)
                .build());
    }

    private OrganizationResponse toOrgResponse(OrganizationEntity org) {
        return OrganizationResponse.builder()
                .id(org.getId())
                .name(org.getName())
                .type(org.getType())
                .legalEntityType(org.getLegalEntityType())
                .status(org.getStatus())
                .rejectReason(org.getRejectReason())
                .resubmitCount(org.getResubmitCount())
                .identityVerified(org.isIdentityVerified())
                .identityVerifiedAt(org.getIdentityVerifiedAt())
                .identityEvidenceRefs(org.getIdentityEvidenceRefs())
                .pendingLegalEntityUpgrade(org.getPendingLegalEntityUpgrade())
                .pendingTypeUpgrade(org.getPendingTypeUpgrade())
                .taxCode(org.getTaxCode())
                .phone(org.getPhone())
                .city(org.getCity())
                .address(org.getAddress())
                .description(org.getDescription())
                .ownerUserId(org.getOwnerUserId())
                .version(org.getVersion())
                .createdAt(org.getCreatedAt())
                .updatedAt(org.getUpdatedAt())
                .build();
    }

    private OrganizationMemberResponse toMemberResponse(OrganizationMemberEntity m) {
        return toMemberResponse(m, null);
    }

    private OrganizationMemberResponse toMemberResponse(
            OrganizationMemberEntity m, SupabaseRoleClient.ProfileSummary profile) {
        return new OrganizationMemberResponse(
                m.getId(),
                m.getOrganizationId(),
                m.getUserId(),
                profile != null ? profile.fullName() : null,
                profile != null ? profile.email() : null,
                m.getRole(),
                m.getStatus(),
                m.getJoinedAt());
    }
}
