package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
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
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.media.ProviderMediaAdapter.AuthoritativeMediaItem;
import com.homecare.provider.repository.CategoryRequirementRepository;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialHistoryRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.CredentialTypeRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.TechnicianRepository;
import com.homecare.provider.service.CredentialService.CredentialDocumentInput;
import com.homecare.provider.service.CredentialService.CredentialResponse;
import com.homecare.provider.service.CredentialService.SaveCredentialTypeRequest;
import com.homecare.provider.service.CredentialService.UpsertCredentialRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class CredentialServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-03T12:00:00Z");

    private CredentialTypeRepository credentialTypeRepository;
    private CategoryRequirementRepository requirementRepository;
    private CredentialRepository credentialRepository;
    private CredentialDocumentRepository documentRepository;
    private CredentialHistoryRepository historyRepository;
    private ServiceCategoryRepository categoryRepository;
    private ProviderRepository providerRepository;
    private TechnicianRepository technicianRepository;
    private ProviderMediaAdapter mediaAdapter;
    private OfferingEligibilityReconciliationService reconciliationService;
    private CredentialService service;

    private UUID providerId;
    private UUID credTypeId;
    private CredentialTypeEntity credType;
    private ActorContext orgActor;

    @BeforeEach
    void setUp() {
        credentialTypeRepository = mock(CredentialTypeRepository.class);
        requirementRepository = mock(CategoryRequirementRepository.class);
        credentialRepository = mock(CredentialRepository.class);
        documentRepository = mock(CredentialDocumentRepository.class);
        historyRepository = mock(CredentialHistoryRepository.class);
        categoryRepository = mock(ServiceCategoryRepository.class);
        providerRepository = mock(ProviderRepository.class);
        technicianRepository = mock(TechnicianRepository.class);
        mediaAdapter = mock(ProviderMediaAdapter.class);
        reconciliationService = mock(OfferingEligibilityReconciliationService.class);

        Clock fixedClock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        service = new CredentialService(
                credentialTypeRepository,
                requirementRepository,
                credentialRepository,
                documentRepository,
                historyRepository,
                categoryRepository,
                providerRepository,
                technicianRepository,
                mediaAdapter,
                reconciliationService,
                new ObjectMapper(),
                fixedClock);

        providerId = UUID.randomUUID();
        credTypeId = UUID.randomUUID();
        credType = CredentialTypeEntity.builder()
                .id(credTypeId)
                .code("ELECTRICAL_SAFETY_CERT")
                .name("Chứng chỉ an toàn điện")
                .defaultTargetScope(CredentialTargetScope.ORGANIZATION)
                .defaultRequiresExpiry(true)
                .active(true)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();
        orgActor = new ActorContext(
                "org-user-1",
                AccessMode.ORGANIZATION,
                providerId,
                Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER),
                Set.of(RbacConstants.PERM_SERVICE_MANAGE));

        when(providerRepository.findById(providerId)).thenReturn(Optional.of(
                ProviderEntity.builder().id(providerId).organizationId(providerId).status("ACTIVE").build()));
        when(credentialTypeRepository.findById(credTypeId)).thenReturn(Optional.of(credType));
        when(credentialRepository.save(any(CredentialEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(documentRepository.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void createCredentialTypeNormalizesCodeAndRejectsDuplicates() {
        when(credentialTypeRepository.existsByCodeIgnoreCase("SOLAR_SAFE_CERT")).thenReturn(false);
        when(credentialTypeRepository.save(any(CredentialTypeEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        var created = service.createCredentialType(
                new SaveCredentialTypeRequest(
                        " solar_safe_cert ", "Chứng chỉ an toàn điện mặt trời", "Mô tả",
                        CredentialTargetScope.ORGANIZATION, true, true),
                "admin-1");
        assertThat(created.code()).isEqualTo("SOLAR_SAFE_CERT");

        when(credentialTypeRepository.existsByCodeIgnoreCase("SOLAR_SAFE_CERT")).thenReturn(true);
        assertThatThrownBy(() -> service.createCredentialType(
                new SaveCredentialTypeRequest("SOLAR_SAFE_CERT", "Dup", null, null, null, null),
                "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.CONFLICT.name());
    }

    @Test
    void submitOrgCredentialEnforcesExpiryWhenRequiredAndResetsVerifiedOnResubmit() {
        ServiceCategoryEntity elecCat = ServiceCategoryEntity.builder()
                .id(UUID.randomUUID())
                .code("ELECTRICAL_REPAIR")
                .name("Điện dân dụng")
                .active(true)
                .build();
        CategoryRequirementEntity expiryReq = CategoryRequirementEntity.builder()
                .id(UUID.randomUUID())
                .categoryId(elecCat.getId())
                .credentialType(credType)
                .targetScope(CredentialTargetScope.ORGANIZATION)
                .required(true)
                .requiresExpiry(true)
                .build();
        when(requirementRepository.findByCredentialTypeId(credTypeId)).thenReturn(List.of(expiryReq));
        when(categoryRepository.findAllById(any())).thenReturn(List.of(elecCat));

        UUID mediaId = UUID.randomUUID();
        List<CredentialDocumentInput> docs = List.of(
                new CredentialDocumentInput(mediaId, "orgs/1/cert.pdf", "private-docs", "cert.pdf", "application/pdf", 1024L));

        // Missing expiresAt rejected
        assertThatThrownBy(() -> service.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(null, "CERT-01", "EVN", null, docs, null),
                orgActor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());

        // Past expiresAt rejected
        assertThatThrownBy(() -> service.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(FIXED_NOW.minusSeconds(3600), "CERT-01", "EVN", null, docs, null),
                orgActor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());

        // Valid future expiresAt while previously VERIFIED -> resets to PENDING and attaches PRIVATE_DOCUMENT
        UUID existingCredId = UUID.randomUUID();
        UUID oldMediaId = UUID.randomUUID();
        when(credentialRepository.findByOwnerTypeAndOwnerIdAndCredentialTypeId(
                CredentialTargetScope.ORGANIZATION, providerId, credTypeId))
                .thenReturn(Optional.of(CredentialEntity.builder()
                        .id(existingCredId)
                        .ownerType(CredentialTargetScope.ORGANIZATION)
                        .ownerId(providerId)
                        .credentialType(credType)
                        .status(CredentialStatus.VERIFIED)
                        .verifiedBy("admin-1")
                        .verifiedAt(FIXED_NOW.minusSeconds(7200))
                        .createdAt(FIXED_NOW.minusSeconds(7200))
                        .updatedAt(FIXED_NOW.minusSeconds(7200))
                        .build()));
        when(documentRepository.findByCredentialIdOrderByCreatedAtAsc(existingCredId))
                .thenReturn(List.of(CredentialDocumentEntity.builder()
                        .id(UUID.randomUUID())
                        .credentialId(existingCredId)
                        .mediaId(oldMediaId)
                        .fileName("old.pdf")
                        .createdAt(FIXED_NOW.minusSeconds(7200))
                        .build()));

        when(historyRepository.findByCredentialIdOrderByOccurredAtDesc(existingCredId))
                .thenReturn(List.of(CredentialHistoryEntity.builder()
                        .id(UUID.randomUUID())
                        .credentialId(existingCredId)
                        .ownerType(CredentialTargetScope.ORGANIZATION)
                        .ownerId(providerId)
                        .credentialTypeId(credTypeId)
                        .eventType("VERIFIED")
                        .status(CredentialStatus.VERIFIED)
                        .documentsJson("[{\"mediaId\":\"" + oldMediaId + "\",\"objectKey\":\"orgs/1/old.pdf\",\"bucket\":\"private-docs\",\"fileName\":\"old.pdf\"}]")
                        .occurredAt(FIXED_NOW.minusSeconds(7200))
                        .build()));
        when(mediaAdapter.reserveMediaIdsWithMetadata(
                eq("org-user-1"), eq(providerId), eq(MediaPurpose.PRIVATE_DOCUMENT),
                eq("CREDENTIAL"), eq(existingCredId), eq(List.of(mediaId)), eq(List.of()), any(Instant.class)))
                .thenReturn(List.of(new AuthoritativeMediaItem(
                        mediaId,
                        "private-docs",
                        "private_document/org-user-1/" + mediaId + ".pdf",
                        "authoritative-evn.pdf",
                        "application/pdf",
                        20480L,
                        null,
                        "PRIVATE_DOCUMENT",
                        "RESERVED",
                        "provider-service",
                        "CREDENTIAL",
                        existingCredId.toString(),
                        "org-user-1",
                        providerId)));

        Instant futureExpiry = FIXED_NOW.plusSeconds(86400 * 30L);
        CredentialResponse saved = service.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(futureExpiry, "CERT-02", "EVN", null, docs, null),
                orgActor);
        assertThat(saved.status()).isEqualTo(CredentialStatus.PENDING);
        assertThat(saved.effectiveStatus()).isEqualTo(EffectiveRequirementStatus.PENDING);
        assertThat(saved.verifiedBy()).isNull();
        // Authoritative Media Service metadata overwrites client-supplied objectKey/fileName/fileSize
        assertThat(saved.documents()).hasSize(1);
        assertThat(saved.documents().get(0).objectKey())
                .isEqualTo("private_document/org-user-1/" + mediaId + ".pdf");
        assertThat(saved.documents().get(0).fileName()).isEqualTo("authoritative-evn.pdf");
        assertThat(saved.documents().get(0).fileSize()).isEqualTo(20480L);
        // Historical verified proof media (oldMediaId) must NOT be detached when submitting a renewal
        verify(mediaAdapter).reserveMediaIdsWithMetadata(
                eq("org-user-1"), eq(providerId), eq(MediaPurpose.PRIVATE_DOCUMENT),
                eq("CREDENTIAL"), eq(existingCredId), eq(List.of(mediaId)), eq(List.of()), any(Instant.class));
        verify(historyRepository).save(any(CredentialHistoryEntity.class));
    }

    @Test
    void deleteAllowsUnreviewedPendingDraftAndBlocksAuditedCredentials() {
        UUID pendingId = UUID.randomUUID();
        UUID draftMediaId = UUID.randomUUID();
        CredentialEntity pendingDraft = CredentialEntity.builder()
                .id(pendingId)
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(providerId)
                .credentialType(credType)
                .status(CredentialStatus.PENDING)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();
        when(credentialRepository.findById(pendingId)).thenReturn(Optional.of(pendingDraft));
        when(historyRepository.existsByCredentialIdAndEventTypeIn(eq(pendingId), any())).thenReturn(false);
        when(documentRepository.findByCredentialIdOrderByCreatedAtAsc(pendingId))
                .thenReturn(List.of(CredentialDocumentEntity.builder()
                        .id(UUID.randomUUID())
                        .credentialId(pendingId)
                        .mediaId(draftMediaId)
                        .fileName("draft.pdf")
                        .createdAt(FIXED_NOW)
                        .build()));

        service.deleteOrgCredential(pendingId, orgActor);
        verify(historyRepository).deleteByCredentialId(pendingId);
        verify(documentRepository).deleteByCredentialId(pendingId);
        verify(credentialRepository).delete(pendingDraft);
        verify(mediaAdapter).enqueueDetached(eq("CREDENTIAL"), eq(pendingId), eq(List.of(draftMediaId)), eq(FIXED_NOW));

        // VERIFIED, REVOKED, REJECTED, or re-submitted PENDING with prior review history cannot be deleted
        UUID auditedId = UUID.randomUUID();
        CredentialEntity verified = CredentialEntity.builder()
                .id(auditedId)
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(providerId)
                .credentialType(credType)
                .status(CredentialStatus.VERIFIED)
                .verifiedAt(FIXED_NOW)
                .build();
        when(credentialRepository.findById(auditedId)).thenReturn(Optional.of(verified));
        assertThatThrownBy(() -> service.deleteOrgCredential(auditedId, orgActor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.CONFLICT.name());

        UUID resubmittedId = UUID.randomUUID();
        CredentialEntity resubmitted = CredentialEntity.builder()
                .id(resubmittedId)
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(providerId)
                .credentialType(credType)
                .status(CredentialStatus.PENDING)
                .build();
        when(credentialRepository.findById(resubmittedId)).thenReturn(Optional.of(resubmitted));
        when(historyRepository.existsByCredentialIdAndEventTypeIn(eq(resubmittedId), any())).thenReturn(true);
        assertThatThrownBy(() -> service.deleteOrgCredential(resubmittedId, orgActor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.CONFLICT.name());
    }

    @Test
    void verifyRejectsEmptyDocumentsOrExpiredDateAndRejectDeactivatesOfferings() {
        UUID credId = UUID.randomUUID();
        CredentialEntity cred = CredentialEntity.builder()
                .id(credId)
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(providerId)
                .credentialType(credType)
                .status(CredentialStatus.PENDING)
                .expiresAt(FIXED_NOW.minusSeconds(60))
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();
        when(credentialRepository.findById(credId)).thenReturn(Optional.of(cred));
        when(documentRepository.findByCredentialIdOrderByCreatedAtAsc(credId)).thenReturn(List.of());

        // Empty docs cannot be verified
        assertThatThrownBy(() -> service.verifyCredential(credId, CredentialStatus.VERIFIED, null, "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());

        // Non-empty docs + expired date cannot be verified
        when(documentRepository.findByCredentialIdOrderByCreatedAtAsc(credId))
                .thenReturn(List.of(CredentialDocumentEntity.builder()
                        .id(UUID.randomUUID()).credentialId(credId).mediaId(UUID.randomUUID())
                        .fileName("doc.pdf").createdAt(FIXED_NOW).build()));
        assertThatThrownBy(() -> service.verifyCredential(credId, CredentialStatus.VERIFIED, null, "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());

        // Rejecting delegates offering reconciliation to OfferingEligibilityReconciliationService
        CredentialResponse rejected = service.verifyCredential(
                credId, CredentialStatus.REJECTED, "Ảnh mờ không đọc được", "admin-1");
        assertThat(rejected.status()).isEqualTo(CredentialStatus.REJECTED);
        verify(reconciliationService).reconcileProviderOfferings(
                eq(providerId), eq("CREDENTIAL_REJECTED"), eq(FIXED_NOW));
    }

    @Test
    void submitRejectsUnknownObjectKeyBypassAndOverwritesSpoofedMetadata() {
        Instant futureExpiry = FIXED_NOW.plusSeconds(86400 * 30L);

        // 1. Unknown objectKey without mediaId must be rejected cleanly before saving or calling media-service
        List<CredentialDocumentInput> inventedKeyDocs = List.of(
                new CredentialDocumentInput(null, "organizations/victim-user/secret.pdf", "private-docs", "secret.pdf", "application/pdf", 999L));
        assertThatThrownBy(() -> service.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(futureExpiry, "CERT-SPOOF", "EVN", null, inventedKeyDocs, null),
                orgActor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());
        verify(credentialRepository, never()).save(any());
        verify(mediaAdapter, never()).reserveMediaIdsWithMetadata(any(), any(), any(), any(), any(), any(), any(), any());

        // 2. Resubmitting a migrated legacy objectKey already owned by THIS credential preserves authoritative stored metadata
        UUID migratedCredId = UUID.randomUUID();
        when(credentialRepository.findByOwnerTypeAndOwnerIdAndCredentialTypeId(
                CredentialTargetScope.ORGANIZATION, providerId, credTypeId))
                .thenReturn(Optional.of(CredentialEntity.builder()
                        .id(migratedCredId)
                        .ownerType(CredentialTargetScope.ORGANIZATION)
                        .ownerId(providerId)
                        .credentialType(credType)
                        .status(CredentialStatus.PENDING)
                        .createdAt(FIXED_NOW.minusSeconds(3600))
                        .updatedAt(FIXED_NOW.minusSeconds(3600))
                        .build()));
        when(documentRepository.findByCredentialIdOrderByCreatedAtAsc(migratedCredId))
                .thenReturn(List.of(CredentialDocumentEntity.builder()
                        .id(UUID.randomUUID())
                        .credentialId(migratedCredId)
                        .objectKey("organizations/org-user-1/migrated-cert.pdf")
                        .bucket("private-docs")
                        .fileName("server-cert.pdf")
                        .contentType("application/pdf")
                        .fileSize(2048L)
                        .createdAt(FIXED_NOW.minusSeconds(3600))
                        .build()));
        CredentialResponse legacyCredResponse = service.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(
                        futureExpiry, null, null, null,
                        List.of(new CredentialDocumentInput(
                                null,
                                "organizations/org-user-1/migrated-cert.pdf",
                                "spoofed-bucket",
                                "spoofed.exe",
                                "application/x-msdownload",
                                1L)),
                        null),
                orgActor);
        assertThat(legacyCredResponse.documents()).hasSize(1);
        assertThat(legacyCredResponse.documents().get(0).bucket()).isEqualTo("private-docs");
        assertThat(legacyCredResponse.documents().get(0).fileName()).isEqualTo("server-cert.pdf");
        assertThat(legacyCredResponse.documents().get(0).contentType()).isEqualTo("application/pdf");
        assertThat(legacyCredResponse.documents().get(0).fileSize()).isEqualTo(2048L);

        // Reset to fresh submission for Media Service metadata overwrite check
        when(credentialRepository.findByOwnerTypeAndOwnerIdAndCredentialTypeId(
                CredentialTargetScope.ORGANIZATION, providerId, credTypeId))
                .thenReturn(Optional.empty());

        // 3. Valid mediaId with spoofed bucket/objectKey/fileName/contentType/fileSize saves authoritative Media Service values
        UUID validMediaId = UUID.randomUUID();
        when(mediaAdapter.reserveMediaIdsWithMetadata(
                eq("org-user-1"), eq(providerId), eq(MediaPurpose.PRIVATE_DOCUMENT),
                eq("CREDENTIAL"), any(), eq(List.of(validMediaId)), eq(List.of()), eq(FIXED_NOW)))
                .thenReturn(List.of(new AuthoritativeMediaItem(
                        validMediaId,
                        "media-private",
                        "private_document/org-user-1/" + validMediaId + ".pdf",
                        "real-scan.pdf",
                        "application/pdf",
                        54321L,
                        null,
                        "PRIVATE_DOCUMENT",
                        "RESERVED",
                        "provider-service",
                        "CREDENTIAL",
                        null,
                        "org-user-1",
                        providerId)));

        CredentialResponse response = service.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(
                        futureExpiry,
                        "CERT-100",
                        "Bộ Công Thương",
                        null,
                        List.of(new CredentialDocumentInput(
                                validMediaId,
                                "organizations/victim/spoofed.pdf",
                                "spoofed-bucket",
                                "fake-name.exe",
                                "application/x-msdownload",
                                1L)),
                        null),
                orgActor);
        assertThat(response.documents()).hasSize(1);
        assertThat(response.documents().get(0).bucket()).isEqualTo("media-private");
        assertThat(response.documents().get(0).objectKey()).isEqualTo("private_document/org-user-1/" + validMediaId + ".pdf");
        assertThat(response.documents().get(0).fileName()).isEqualTo("real-scan.pdf");
        assertThat(response.documents().get(0).contentType()).isEqualTo("application/pdf");
        assertThat(response.documents().get(0).fileSize()).isEqualTo(54321L);
    }

    @Test
    void multipleResubmissionsDetachSupersededPendingDraftsAndReuseReviewedHistoryWithoutReReserving() {
        UUID existingCredId = UUID.randomUUID();
        UUID reviewedMediaId = UUID.randomUUID();
        UUID draftMediaId = UUID.randomUUID();
        UUID replacementMediaId = UUID.randomUUID();
        Instant futureExpiry = FIXED_NOW.plusSeconds(86400 * 60L);

        when(credentialRepository.findByOwnerTypeAndOwnerIdAndCredentialTypeId(
                CredentialTargetScope.ORGANIZATION, providerId, credTypeId))
                .thenReturn(Optional.of(CredentialEntity.builder()
                        .id(existingCredId)
                        .ownerType(CredentialTargetScope.ORGANIZATION)
                        .ownerId(providerId)
                        .credentialType(credType)
                        .status(CredentialStatus.PENDING)
                        .createdAt(FIXED_NOW.minusSeconds(7200))
                        .updatedAt(FIXED_NOW.minusSeconds(3600))
                        .build()));

        // Current documents have ONLY unreviewed draftMediaId (previous renewal replaced reviewedMediaId)
        when(documentRepository.findByCredentialIdOrderByCreatedAtAsc(existingCredId))
                .thenReturn(List.of(CredentialDocumentEntity.builder()
                        .id(UUID.randomUUID())
                        .credentialId(existingCredId)
                        .mediaId(draftMediaId)
                        .objectKey("private_document/org-user-1/" + draftMediaId + ".pdf")
                        .bucket("media-private")
                        .fileName("draft-typo.pdf")
                        .createdAt(FIXED_NOW.minusSeconds(3600))
                        .build()));

        // History contains both an older VERIFIED event (reviewedMediaId) and a RESUBMITTED event (draftMediaId)
        when(historyRepository.findByCredentialIdOrderByOccurredAtDesc(existingCredId))
                .thenReturn(List.of(
                        CredentialHistoryEntity.builder()
                                .id(UUID.randomUUID())
                                .credentialId(existingCredId)
                                .eventType("RESUBMITTED")
                                .status(CredentialStatus.PENDING)
                                .documentsJson("[{\"mediaId\":\"" + draftMediaId + "\",\"objectKey\":\"private_document/org-user-1/" + draftMediaId + ".pdf\"}]")
                                .occurredAt(FIXED_NOW.minusSeconds(3600))
                                .build(),
                        CredentialHistoryEntity.builder()
                                .id(UUID.randomUUID())
                                .credentialId(existingCredId)
                                .eventType("VERIFIED")
                                .status(CredentialStatus.VERIFIED)
                                .documentsJson("[{\"mediaId\":\"" + reviewedMediaId + "\",\"objectKey\":\"private_document/org-user-1/" + reviewedMediaId + ".pdf\",\"bucket\":\"media-private\",\"fileName\":\"verified-license.pdf\",\"contentType\":\"application/pdf\",\"fileSize\":8888}]")
                                .occurredAt(FIXED_NOW.minusSeconds(7200))
                                .build()));

        // Step A: Resubmit with new replacementMediaId -> draftMediaId MUST be in removedMediaIds while reviewedMediaId stays protected
        when(mediaAdapter.reserveMediaIdsWithMetadata(
                eq("org-user-1"), eq(providerId), eq(MediaPurpose.PRIVATE_DOCUMENT),
                eq("CREDENTIAL"), eq(existingCredId), eq(List.of(replacementMediaId)), eq(List.of(draftMediaId)), eq(FIXED_NOW)))
                .thenReturn(List.of(new AuthoritativeMediaItem(
                        replacementMediaId,
                        "media-private",
                        "private_document/org-user-1/" + replacementMediaId + ".pdf",
                        "replacement.pdf",
                        "application/pdf",
                        12000L,
                        null,
                        "PRIVATE_DOCUMENT",
                        "RESERVED",
                        "provider-service",
                        "CREDENTIAL",
                        existingCredId.toString(),
                        "org-user-1",
                        providerId)));

        service.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(
                        futureExpiry, "CERT-03", "EVN", null,
                        List.of(new CredentialDocumentInput(replacementMediaId, null, null, null, null, null)),
                        null),
                orgActor);

        verify(mediaAdapter).reserveMediaIdsWithMetadata(
                eq("org-user-1"), eq(providerId), eq(MediaPurpose.PRIVATE_DOCUMENT),
                eq("CREDENTIAL"), eq(existingCredId), eq(List.of(replacementMediaId)), eq(List.of(draftMediaId)), eq(FIXED_NOW));

        // Step B: Re-selecting reviewedMediaId from same credential's reviewed history (no new uploads)
        // must validate via getMediaBatch (NOT reserveMedia) and detach draftMediaId via enqueueDetached
        when(mediaAdapter.getMediaBatch(List.of(reviewedMediaId)))
                .thenReturn(List.of(new AuthoritativeMediaItem(
                        reviewedMediaId,
                        "media-private",
                        "private_document/org-user-1/" + reviewedMediaId + ".pdf",
                        "verified-license.pdf",
                        "application/pdf",
                        8888L,
                        null,
                        "PRIVATE_DOCUMENT",
                        "ATTACHED",
                        "provider-service",
                        "CREDENTIAL",
                        existingCredId.toString(),
                        "org-user-1",
                        providerId)));

        CredentialResponse reused = service.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(
                        futureExpiry, "CERT-01", "EVN", null,
                        List.of(new CredentialDocumentInput(reviewedMediaId, "spoof/ignored.pdf", "bad-bucket", "bad.pdf", "text/plain", 1L)),
                        null),
                orgActor);

        assertThat(reused.documents()).hasSize(1);
        assertThat(reused.documents().get(0).mediaId()).isEqualTo(reviewedMediaId);
        assertThat(reused.documents().get(0).fileName()).isEqualTo("verified-license.pdf");
        assertThat(reused.documents().get(0).bucket()).isEqualTo("media-private");
        verify(mediaAdapter).getMediaBatch(List.of(reviewedMediaId));
        verify(mediaAdapter).enqueueDetached("CREDENTIAL", existingCredId, List.of(draftMediaId), FIXED_NOW);
    }

    @Test
    void rejectsInvalidHistoryMediaLifecycleAndCrossCredentialOrCrossOrgAccess() {
        UUID existingCredId = UUID.randomUUID();
        UUID deletedHistoryMediaId = UUID.randomUUID();
        UUID unrelatedCredMediaId = UUID.randomUUID();
        Instant futureExpiry = FIXED_NOW.plusSeconds(86400 * 30L);

        when(credentialRepository.findByOwnerTypeAndOwnerIdAndCredentialTypeId(
                CredentialTargetScope.ORGANIZATION, providerId, credTypeId))
                .thenReturn(Optional.of(CredentialEntity.builder()
                        .id(existingCredId)
                        .ownerType(CredentialTargetScope.ORGANIZATION)
                        .ownerId(providerId)
                        .credentialType(credType)
                        .status(CredentialStatus.REJECTED)
                        .createdAt(FIXED_NOW.minusSeconds(7200))
                        .updatedAt(FIXED_NOW.minusSeconds(3600))
                        .build()));
        when(historyRepository.findByCredentialIdOrderByOccurredAtDesc(existingCredId))
                .thenReturn(List.of(CredentialHistoryEntity.builder()
                        .id(UUID.randomUUID())
                        .credentialId(existingCredId)
                        .eventType("REJECTED")
                        .status(CredentialStatus.REJECTED)
                        .documentsJson("[{\"mediaId\":\"" + deletedHistoryMediaId + "\",\"objectKey\":\"k.pdf\"}]")
                        .occurredAt(FIXED_NOW.minusSeconds(3600))
                        .build()));

        // 1. Deleted / invalid lifecycle state in history media must be rejected
        when(mediaAdapter.getMediaBatch(List.of(deletedHistoryMediaId)))
                .thenReturn(List.of(new AuthoritativeMediaItem(
                        deletedHistoryMediaId,
                        "media-private",
                        "k.pdf",
                        "k.pdf",
                        "application/pdf",
                        1000L,
                        null,
                        "PRIVATE_DOCUMENT",
                        "DELETE_PENDING",
                        "provider-service",
                        "CREDENTIAL",
                        existingCredId.toString(),
                        "org-user-1",
                        providerId)));
        assertThatThrownBy(() -> service.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(
                        futureExpiry, null, null, null,
                        List.of(new CredentialDocumentInput(deletedHistoryMediaId, null, null, null, null, null)),
                        null),
                orgActor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.CONFLICT.name());

        // 2. Unrelated credential's mediaId (not in this credential's docs/history) hits reserveMedia -> rejected when ATTACHED
        when(mediaAdapter.reserveMediaIdsWithMetadata(
                eq("org-user-1"), eq(providerId), eq(MediaPurpose.PRIVATE_DOCUMENT),
                eq("CREDENTIAL"), eq(existingCredId), eq(List.of(unrelatedCredMediaId)), eq(List.of()), eq(FIXED_NOW)))
                .thenThrow(new DomainException(CommonErrorCode.CONFLICT, "Media is not VERIFIED (status=ATTACHED)."));
        assertThatThrownBy(() -> service.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(
                        futureExpiry, null, null, null,
                        List.of(new CredentialDocumentInput(unrelatedCredMediaId, null, null, null, null, null)),
                        null),
                orgActor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.CONFLICT.name());

        // 3. History query rejects cross-organization access
        UUID otherOrgId = UUID.randomUUID();
        UUID otherProviderId = UUID.randomUUID();
        when(providerRepository.findById(otherOrgId)).thenReturn(Optional.empty());
        when(providerRepository.findByOrganizationId(otherOrgId)).thenReturn(Optional.of(
                ProviderEntity.builder().id(otherProviderId).organizationId(otherOrgId).status("ACTIVE").build()));
        when(credentialRepository.findById(existingCredId)).thenReturn(Optional.of(CredentialEntity.builder()
                .id(existingCredId)
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(providerId)
                .credentialType(credType)
                .status(CredentialStatus.REJECTED)
                .build()));
        ActorContext otherOrgActor = new ActorContext(
                "other-user",
                AccessMode.ORGANIZATION,
                otherOrgId,
                Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER),
                Set.of(RbacConstants.PERM_SERVICE_MANAGE));
        assertThatThrownBy(() -> service.listCurrentOrgCredentialHistory(existingCredId, otherOrgActor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.RESOURCE_FORBIDDEN.name());
    }

    @Test
    void rejectsHistoryMediaWithMissingOrMismatchedOwnershipFields() {
        UUID existingCredId = UUID.randomUUID();
        UUID historyMediaId = UUID.randomUUID();
        Instant futureExpiry = FIXED_NOW.plusSeconds(86400 * 30L);

        when(credentialRepository.findByOwnerTypeAndOwnerIdAndCredentialTypeId(
                CredentialTargetScope.ORGANIZATION, providerId, credTypeId))
                .thenReturn(Optional.of(CredentialEntity.builder()
                        .id(existingCredId)
                        .ownerType(CredentialTargetScope.ORGANIZATION)
                        .ownerId(providerId)
                        .credentialType(credType)
                        .status(CredentialStatus.REJECTED)
                        .createdAt(FIXED_NOW.minusSeconds(7200))
                        .updatedAt(FIXED_NOW.minusSeconds(3600))
                        .build()));
        when(historyRepository.findByCredentialIdOrderByOccurredAtDesc(existingCredId))
                .thenReturn(List.of(CredentialHistoryEntity.builder()
                        .id(UUID.randomUUID())
                        .credentialId(existingCredId)
                        .eventType("REJECTED")
                        .status(CredentialStatus.REJECTED)
                        .documentsJson("[{\"mediaId\":\"" + historyMediaId + "\",\"objectKey\":\"k.pdf\"}]")
                        .occurredAt(FIXED_NOW.minusSeconds(3600))
                        .build()));

        List<AuthoritativeMediaItem> invalidOwnershipItems = List.of(
                new AuthoritativeMediaItem(
                        historyMediaId, "media-private", "k.pdf", "k.pdf", "application/pdf", 1000L, null,
                        "PRIVATE_DOCUMENT", "ATTACHED", "provider-service", "CREDENTIAL", existingCredId.toString(),
                        "org-user-1", null),
                new AuthoritativeMediaItem(
                        historyMediaId, "media-private", "k.pdf", "k.pdf", "application/pdf", 1000L, null,
                        "PRIVATE_DOCUMENT", "ATTACHED", "provider-service", "CREDENTIAL", existingCredId.toString(),
                        "org-user-1", UUID.randomUUID()),
                new AuthoritativeMediaItem(
                        historyMediaId, "media-private", "k.pdf", "k.pdf", "application/pdf", 1000L, null,
                        "PRIVATE_DOCUMENT", "ATTACHED", null, "CREDENTIAL", existingCredId.toString(),
                        "org-user-1", providerId),
                new AuthoritativeMediaItem(
                        historyMediaId, "media-private", "k.pdf", "k.pdf", "application/pdf", 1000L, null,
                        "PRIVATE_DOCUMENT", "ATTACHED", "order-service", "CREDENTIAL", existingCredId.toString(),
                        "org-user-1", providerId),
                new AuthoritativeMediaItem(
                        historyMediaId, "media-private", "k.pdf", "k.pdf", "application/pdf", 1000L, null,
                        "PRIVATE_DOCUMENT", "ATTACHED", "provider-service", null, existingCredId.toString(),
                        "org-user-1", providerId),
                new AuthoritativeMediaItem(
                        historyMediaId, "media-private", "k.pdf", "k.pdf", "application/pdf", 1000L, null,
                        "PRIVATE_DOCUMENT", "ATTACHED", "provider-service", "ORGANIZATION", existingCredId.toString(),
                        "org-user-1", providerId),
                new AuthoritativeMediaItem(
                        historyMediaId, "media-private", "k.pdf", "k.pdf", "application/pdf", 1000L, null,
                        "PRIVATE_DOCUMENT", "ATTACHED", "provider-service", "CREDENTIAL", null,
                        "org-user-1", providerId),
                new AuthoritativeMediaItem(
                        historyMediaId, "media-private", "k.pdf", "k.pdf", "application/pdf", 1000L, null,
                        "PRIVATE_DOCUMENT", "ATTACHED", "provider-service", "CREDENTIAL", UUID.randomUUID().toString(),
                        "org-user-1", providerId));

        for (AuthoritativeMediaItem invalidItem : invalidOwnershipItems) {
            when(mediaAdapter.getMediaBatch(List.of(historyMediaId))).thenReturn(List.of(invalidItem));
            assertThatThrownBy(() -> service.submitOrgCredential(
                    credTypeId,
                    new UpsertCredentialRequest(
                            futureExpiry, null, null, null,
                            List.of(new CredentialDocumentInput(historyMediaId, null, null, null, null, null)),
                            null),
                    orgActor))
                    .isInstanceOf(DomainException.class)
                    .extracting("errorCode")
                    .isEqualTo(CommonErrorCode.RESOURCE_FORBIDDEN.name());
        }
        verify(credentialRepository, never()).save(any());
    }

    @Test
    void failsClosedWithoutDetachingMediaWhenReviewedHistoryJsonIsCorrupt() {
        UUID existingCredId = UUID.randomUUID();
        UUID draftMediaId = UUID.randomUUID();
        UUID newMediaId = UUID.randomUUID();
        Instant futureExpiry = FIXED_NOW.plusSeconds(86400 * 30L);

        when(credentialRepository.findByOwnerTypeAndOwnerIdAndCredentialTypeId(
                CredentialTargetScope.ORGANIZATION, providerId, credTypeId))
                .thenReturn(Optional.of(CredentialEntity.builder()
                        .id(existingCredId)
                        .ownerType(CredentialTargetScope.ORGANIZATION)
                        .ownerId(providerId)
                        .credentialType(credType)
                        .status(CredentialStatus.PENDING)
                        .createdAt(FIXED_NOW.minusSeconds(7200))
                        .updatedAt(FIXED_NOW.minusSeconds(3600))
                        .build()));
        when(documentRepository.findByCredentialIdOrderByCreatedAtAsc(existingCredId))
                .thenReturn(List.of(CredentialDocumentEntity.builder()
                        .id(UUID.randomUUID())
                        .credentialId(existingCredId)
                        .mediaId(draftMediaId)
                        .objectKey("private_document/org-user-1/" + draftMediaId + ".pdf")
                        .bucket("media-private")
                        .fileName("draft.pdf")
                        .createdAt(FIXED_NOW.minusSeconds(3600))
                        .build()));
        when(historyRepository.findByCredentialIdOrderByOccurredAtDesc(existingCredId))
                .thenReturn(List.of(CredentialHistoryEntity.builder()
                        .id(UUID.randomUUID())
                        .credentialId(existingCredId)
                        .eventType("VERIFIED")
                        .status(CredentialStatus.VERIFIED)
                        .documentsJson("{corrupt-json")
                        .occurredAt(FIXED_NOW.minusSeconds(7200))
                        .build()));

        assertThatThrownBy(() -> service.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(
                        futureExpiry, null, null, null,
                        List.of(new CredentialDocumentInput(newMediaId, null, null, null, null, null)),
                        null),
                orgActor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.INTERNAL_ERROR.name());

        verify(mediaAdapter, never()).reserveMediaIdsWithMetadata(any(), any(), any(), any(), any(), any(), any(), any());
        verify(mediaAdapter, never()).enqueueDetached(any(), any(), any(), any());
        verify(credentialRepository, never()).save(any());
    }

    @Test
    void enforcesTwoLevelRbacAndPreservesReminderStageOnNoOpMetadataResubmit() {
        Instant sameExpiry = FIXED_NOW.plusSeconds(86400 * 30L);

        // Two-level RBAC check: personal ROLE_TECHNICIAN, ORG_TECHNICIAN, and ORG_STAFF cannot submit/delete org credentials
        ActorContext personalTech = new ActorContext(
                "personal-tech-1", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_TECHNICIAN), Set.of(), Set.of(), Set.of());
        ActorContext orgTech = new ActorContext(
                "org-tech-1", AccessMode.ORGANIZATION, providerId,
                Set.of(RbacConstants.ROLE_TECHNICIAN), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_TECHNICIAN), Set.of());
        ActorContext orgStaff = new ActorContext(
                "org-staff-1", AccessMode.ORGANIZATION, providerId,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_STAFF), Set.of());

        UpsertCredentialRequest dummyReq = new UpsertCredentialRequest(
                sameExpiry, "CERT-1", "EVN", null,
                List.of(new CredentialDocumentInput(UUID.randomUUID(), null, null, null, null, null)), null);

        for (ActorContext denied : List.of(personalTech, orgTech, orgStaff)) {
            assertThatThrownBy(() -> service.submitOrgCredential(credTypeId, dummyReq, denied))
                    .isInstanceOf(DomainException.class)
                    .extracting("errorCode")
                    .isEqualTo(CommonErrorCode.RESOURCE_FORBIDDEN.name());
            assertThatThrownBy(() -> service.deleteOrgCredential(UUID.randomUUID(), denied))
                    .isInstanceOf(DomainException.class)
                    .extracting("errorCode")
                    .isEqualTo(CommonErrorCode.RESOURCE_FORBIDDEN.name());
        }

        // ORG_ADMIN with service:manage can do metadata-only resubmit keeping same docs + expiresAt without clearing stage
        ActorContext orgAdmin = new ActorContext(
                "org-admin-1", AccessMode.ORGANIZATION, providerId,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_ADMIN), Set.of(RbacConstants.PERM_SERVICE_MANAGE));
        UUID credId = UUID.randomUUID();
        UUID mediaId = UUID.randomUUID();
        String existingKey = "private_document/org-admin-1/" + mediaId + ".pdf";
        CredentialEntity verifiedCred = CredentialEntity.builder()
                .id(credId)
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(providerId)
                .credentialType(credType)
                .status(CredentialStatus.VERIFIED)
                .expiresAt(sameExpiry)
                .renewalReminderStage(30)
                .createdAt(FIXED_NOW.minusSeconds(3600))
                .updatedAt(FIXED_NOW.minusSeconds(1800))
                .build();
        CredentialDocumentEntity existingDoc = CredentialDocumentEntity.builder()
                .id(UUID.randomUUID())
                .credentialId(credId)
                .mediaId(mediaId)
                .objectKey(existingKey)
                .bucket("media-private")
                .fileName("cert.pdf")
                .createdAt(FIXED_NOW.minusSeconds(3600))
                .build();
        when(credentialRepository.findByOwnerTypeAndOwnerIdAndCredentialTypeId(
                CredentialTargetScope.ORGANIZATION, providerId, credTypeId))
                .thenReturn(Optional.of(verifiedCred));
        when(credentialRepository.findById(credId)).thenReturn(Optional.of(verifiedCred));
        when(documentRepository.findByCredentialIdOrderByCreatedAtAsc(credId)).thenReturn(List.of(existingDoc));
        when(historyRepository.findByCredentialIdOrderByOccurredAtDesc(credId)).thenReturn(List.of());
        when(credentialRepository.save(any(CredentialEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(documentRepository.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));

        // Direct re-verification on an already-VERIFIED credential must keep reminder stage intact
        service.verifyCredential(credId, CredentialStatus.VERIFIED, null, "admin-1");
        assertThat(verifiedCred.getRenewalReminderStage()).isEqualTo(30);

        service.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(
                        sameExpiry, "CERT-TYPO-FIX", "EVN", null,
                        List.of(new CredentialDocumentInput(mediaId, null, null, null, null, null)),
                        null),
                orgAdmin);

        assertThat(verifiedCred.getRenewalReminderStage()).isEqualTo(30);
        verify(reconciliationService).reconcileProviderOfferings(
                eq(providerId), eq("CREDENTIAL_RESUBMITTED"), eq(FIXED_NOW));

        // Approving a metadata-only resubmission (PENDING with same expiresAt/docs) must ALSO preserve reminder stage
        service.verifyCredential(credId, CredentialStatus.VERIFIED, null, "admin-1");
        assertThat(verifiedCred.getRenewalReminderStage()).isEqualTo(30);
    }

    @Test
    void setsDeletableFalseForPendingCredentialsWithPreviouslyReviewedHistoryAndTrueForFreshDrafts() {
        UUID freshPendingId = UUID.randomUUID();
        UUID resubmittedPendingId = UUID.randomUUID();
        UUID secondTypeId = UUID.randomUUID();
        CredentialTypeEntity secondType = CredentialTypeEntity.builder()
                .id(secondTypeId)
                .code("BUSINESS_LICENSE")
                .name("Giấy phép kinh doanh")
                .defaultTargetScope(CredentialTargetScope.ORGANIZATION)
                .defaultRequiresExpiry(false)
                .active(true)
                .build();

        CredentialEntity freshPending = CredentialEntity.builder()
                .id(freshPendingId)
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(providerId)
                .credentialType(credType)
                .status(CredentialStatus.PENDING)
                .verifiedAt(null)
                .createdAt(FIXED_NOW.minusSeconds(1200))
                .updatedAt(FIXED_NOW.minusSeconds(600))
                .build();
        CredentialEntity resubmittedAfterVerified = CredentialEntity.builder()
                .id(resubmittedPendingId)
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(providerId)
                .credentialType(secondType)
                .status(CredentialStatus.PENDING)
                .verifiedAt(null)
                .createdAt(FIXED_NOW.minusSeconds(7200))
                .updatedAt(FIXED_NOW.minusSeconds(300))
                .build();

        when(credentialRepository.findByOwnerTypeAndOwnerIdOrderByUpdatedAtDescCreatedAtDesc(
                CredentialTargetScope.ORGANIZATION, providerId))
                .thenReturn(List.of(resubmittedAfterVerified, freshPending));
        when(documentRepository.findByCredentialIdInOrderByCreatedAtAsc(any())).thenReturn(List.of());
        when(requirementRepository.findAll()).thenReturn(List.of());
        when(historyRepository.findCredentialIdsWithHistoryEventTypes(any(), any()))
                .thenReturn(Set.of(resubmittedPendingId));

        List<CredentialResponse> list = service.listCurrentOrgCredentials(providerId);
        assertThat(list).hasSize(2);
        CredentialResponse resubmittedDto = list.stream()
                .filter(c -> c.id().equals(resubmittedPendingId)).findFirst().orElseThrow();
        CredentialResponse freshDto = list.stream()
                .filter(c -> c.id().equals(freshPendingId)).findFirst().orElseThrow();

        assertThat(resubmittedDto.status()).isEqualTo(CredentialStatus.PENDING);
        assertThat(resubmittedDto.deletable()).isFalse();
        assertThat(freshDto.status()).isEqualTo(CredentialStatus.PENDING);
        assertThat(freshDto.deletable()).isTrue();
    }
}
