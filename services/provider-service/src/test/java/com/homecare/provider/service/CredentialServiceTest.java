package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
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
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.repository.CategoryRequirementRepository;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialHistoryRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.CredentialTypeRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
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
    private ServiceOfferingRepository offeringRepository;
    private ProviderRepository providerRepository;
    private ProviderOutboxEventRepository outboxRepository;
    private ProviderMediaAdapter mediaAdapter;
    private QualificationEligibilityService eligibilityService;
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
        offeringRepository = mock(ServiceOfferingRepository.class);
        providerRepository = mock(ProviderRepository.class);
        outboxRepository = mock(ProviderOutboxEventRepository.class);
        mediaAdapter = mock(ProviderMediaAdapter.class);
        eligibilityService = mock(QualificationEligibilityService.class);

        Clock fixedClock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        service = new CredentialService(
                credentialTypeRepository,
                requirementRepository,
                credentialRepository,
                documentRepository,
                historyRepository,
                categoryRepository,
                offeringRepository,
                providerRepository,
                outboxRepository,
                mediaAdapter,
                eligibilityService,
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

        Instant futureExpiry = FIXED_NOW.plusSeconds(86400 * 30L);
        CredentialResponse saved = service.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(futureExpiry, "CERT-02", "EVN", null, docs, null),
                orgActor);
        assertThat(saved.status()).isEqualTo(CredentialStatus.PENDING);
        assertThat(saved.effectiveStatus()).isEqualTo(EffectiveRequirementStatus.PENDING);
        assertThat(saved.verifiedBy()).isNull();
        // Historical verified proof media (oldMediaId) must NOT be detached when submitting a renewal
        verify(mediaAdapter).reserveMediaIdsAndEnqueueAttached(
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

        // Rejecting deactivates affected active offerings
        ServiceOffering activeOffering = ServiceOffering.builder()
                .id(UUID.randomUUID())
                .providerId(providerId)
                .category("ELECTRICAL_REPAIR")
                .name("Sửa điện")
                .active(true)
                .build();
        when(offeringRepository.findByProviderIdAndActiveTrue(providerId)).thenReturn(List.of(activeOffering));
        when(eligibilityService.isEligible(providerId, "ELECTRICAL_REPAIR")).thenReturn(false);

        CredentialResponse rejected = service.verifyCredential(
                credId, CredentialStatus.REJECTED, "Ảnh mờ không đọc được", "admin-1");
        assertThat(rejected.status()).isEqualTo(CredentialStatus.REJECTED);
        assertThat(activeOffering.isActive()).isFalse();
        verify(outboxRepository).save(any());
    }
}
