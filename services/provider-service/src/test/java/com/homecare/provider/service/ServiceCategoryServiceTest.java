package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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
import com.homecare.provider.service.ServiceCategoryService.AdminServiceCategoryResponse;
import com.homecare.provider.service.ServiceCategoryService.CategoryRequirementInput;
import com.homecare.provider.service.ServiceCategoryService.CreateServiceCategoryRequest;
import com.homecare.provider.service.ServiceCategoryService.UpdateServiceCategoryRequest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

class ServiceCategoryServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-03T12:00:00Z");

    private ServiceCategoryRepository categoryRepository;
    private ServiceOfferingRepository offeringRepository;
    private CategoryRequirementRepository requirementRepository;
    private CredentialTypeRepository credentialTypeRepository;
    private ProviderMediaAdapter mediaAdapter;
    private OfferingEligibilityReconciliationService reconciliationService;
    private EntityManager entityManager;
    private ServiceCategoryService service;

    @BeforeEach
    void setUp() {
        categoryRepository = mock(ServiceCategoryRepository.class);
        offeringRepository = mock(ServiceOfferingRepository.class);
        requirementRepository = mock(CategoryRequirementRepository.class);
        credentialTypeRepository = mock(CredentialTypeRepository.class);
        mediaAdapter = mock(ProviderMediaAdapter.class);
        reconciliationService = mock(OfferingEligibilityReconciliationService.class);
        entityManager = mock(EntityManager.class);
        service = new ServiceCategoryService(
                categoryRepository,
                offeringRepository,
                requirementRepository,
                credentialTypeRepository,
                mediaAdapter,
                reconciliationService,
                entityManager,
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }

    @Test
    void createNormalizesCodeAttachesThumbnailAndSupportsZeroDayWorkmanship() {
        UUID mediaId = UUID.randomUUID();
        when(categoryRepository.existsByCodeIgnoreCase("SOLAR_CLEAN")).thenReturn(false);
        when(categoryRepository.save(any(ServiceCategoryEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(mediaAdapter.reserveMediaIdsAndEnqueueAttached(
                eq("admin-1"), eq(null), eq(MediaPurpose.PUBLIC_IMAGE),
                eq("SERVICE_CATEGORY"), any(UUID.class), eq(List.of(mediaId)), eq(List.of()), any(Instant.class)))
                .thenReturn(List.of("https://cdn.example/public-catalog/solar.webp"));

        AdminServiceCategoryResponse created = service.createCategory(
                new CreateServiceCategoryRequest(
                        " solar_clean ",
                        "Vệ sinh pin mặt trời",
                        "Bảo dưỡng định kỳ",
                        mediaId,
                        null,
                        "sun",
                        7,
                        true,
                        false,
                        0,
                        14,
                        0,
                        CategoryRiskLevel.LOW,
                        null),
                "admin-1");

        assertThat(created.code()).isEqualTo("SOLAR_CLEAN");
        assertThat(created.minWorkmanshipDays()).isEqualTo(0);
        assertThat(created.defaultWorkmanshipDays()).isEqualTo(0);
        assertThat(created.riskLevel()).isEqualTo(CategoryRiskLevel.LOW);
        assertThat(created.thumbnailMediaId()).isEqualTo(mediaId);
        assertThat(created.thumbnailUrl()).isEqualTo("https://cdn.example/public-catalog/solar.webp");
        verify(mediaAdapter).reserveMediaIdsAndEnqueueAttached(
                eq("admin-1"), eq(null), eq(MediaPurpose.PUBLIC_IMAGE),
                eq("SERVICE_CATEGORY"), eq(created.id()), eq(List.of(mediaId)), eq(List.of()), any(Instant.class));
    }

    @Test
    void createSyncsInlineRequirementsAndBlocksActiveRequiredTechnicianScopeUntil033() {
        UUID orgCertId = UUID.randomUUID();
        UUID techCertId = UUID.randomUUID();
        CredentialTypeEntity orgCert = CredentialTypeEntity.builder()
                .id(orgCertId)
                .code("ELEC_CONTRACTOR")
                .name("Hồ sơ năng lực thi công điện")
                .defaultTargetScope(CredentialTargetScope.ORGANIZATION)
                .defaultRequiresExpiry(true)
                .active(true)
                .build();
        CredentialTypeEntity techCert = CredentialTypeEntity.builder()
                .id(techCertId)
                .code("ELEC_TECH_CERT")
                .name("Chứng chỉ chuyên môn điện")
                .defaultTargetScope(CredentialTargetScope.TECHNICIAN)
                .defaultRequiresExpiry(true)
                .active(true)
                .build();
        when(categoryRepository.existsByCodeIgnoreCase("SOLAR_PANEL_CARE")).thenReturn(false);
        when(credentialTypeRepository.findAllById(any())).thenReturn(List.of(orgCert, techCert));
        when(categoryRepository.save(any(ServiceCategoryEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(requirementRepository.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));

        // Active publish with required TECHNICIAN requirement is blocked in 03.1
        assertThatThrownBy(() -> service.createCategory(
                new CreateServiceCategoryRequest(
                        "SOLAR_PANEL_CARE", "Lắp đặt & bảo trì điện mặt trời", null, null, null, "sun",
                        8, true, null, 7, 90, 30, CategoryRiskLevel.MEDIUM,
                        List.of(
                                new CategoryRequirementInput(orgCertId, CredentialTargetScope.ORGANIZATION, true, true, 1),
                                new CategoryRequirementInput(techCertId, CredentialTargetScope.TECHNICIAN, true, true, 2))),
                "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.CONFLICT.name());

        // Saving as INACTIVE draft with required TECHNICIAN requirement is permitted for preview
        AdminServiceCategoryResponse draft = service.createCategory(
                new CreateServiceCategoryRequest(
                        "SOLAR_PANEL_CARE", "Lắp đặt & bảo trì điện mặt trời", null, null, null, "sun",
                        8, false, null, 7, 90, 30, CategoryRiskLevel.MEDIUM,
                        List.of(
                                new CategoryRequirementInput(orgCertId, CredentialTargetScope.ORGANIZATION, true, true, 1),
                                new CategoryRequirementInput(techCertId, CredentialTargetScope.TECHNICIAN, true, true, 2))),
                "admin-1");
        assertThat(draft.active()).isFalse();
        assertThat(draft.requiresQualification()).isTrue();
        assertThat(draft.riskLevel()).isEqualTo(CategoryRiskLevel.MEDIUM);
        assertThat(draft.requirements()).hasSize(2);

        // Activating later via status toggle is still blocked while required TECHNICIAN requirement exists
        ServiceCategoryEntity storedDraft = ServiceCategoryEntity.builder()
                .id(draft.id())
                .code("SOLAR_PANEL_CARE")
                .name("Lắp đặt & bảo trì điện mặt trời")
                .active(false)
                .requiresQualification(true)
                .riskLevel(CategoryRiskLevel.MEDIUM)
                .build();
        when(categoryRepository.findById(draft.id())).thenReturn(Optional.of(storedDraft));
        when(requirementRepository.existsByCategoryIdAndTargetScopeAndRequiredTrue(
                draft.id(), CredentialTargetScope.TECHNICIAN)).thenReturn(true);

        assertThatThrownBy(() -> service.updateCategoryStatus(draft.id(), true, null, "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.CONFLICT.name());
    }

    @Test
    void createRejectsDuplicateCodeAndInvalidBounds() {
        when(categoryRepository.existsByCodeIgnoreCase("PLUMBING")).thenReturn(true);

        assertThatThrownBy(() -> service.createCategory(
                new CreateServiceCategoryRequest(
                        "plumbing", "Ống nước", null, null, null, null, 1, true, false, 7, 90, 30, null, null),
                "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.CONFLICT.name());

        when(categoryRepository.existsByCodeIgnoreCase("NEW_CAT")).thenReturn(false);
        assertThatThrownBy(() -> service.createCategory(
                new CreateServiceCategoryRequest(
                        "NEW_CAT", "New", null, null, null, null, 1, true, false, 7, 30, 5, null, null),
                "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());
        assertThatThrownBy(() -> service.createCategory(
                new CreateServiceCategoryRequest(
                        "NEW_CAT", "New", "x".repeat(501), null, null, null, 1, true, false, 7, 30, 14, null, null),
                "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());
        assertThatThrownBy(() -> service.createCategory(
                new CreateServiceCategoryRequest(
                        "NEW_CAT", "New", null, null, "https://spoofed.example/a.png", null, 1, true, false, 7, 30, 14, null, null),
                "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());
        verifyNoInteractions(mediaAdapter);
    }

    @Test
    void updateRejectsCodeMutationReplacesAndClearsThumbnailAndTogglesStatus() {
        UUID id = UUID.randomUUID();
        UUID oldMediaId = UUID.randomUUID();
        UUID newMediaId = UUID.randomUUID();
        ServiceCategoryEntity existing = ServiceCategoryEntity.builder()
                .id(id)
                .code("ELECTRICAL_REPAIR")
                .name("Điện dân dụng")
                .thumbnailMediaId(oldMediaId)
                .thumbnailUrl("https://cdn.example/old.png")
                .displayOrder(3)
                .active(true)
                .requiresQualification(true)
                .riskLevel(CategoryRiskLevel.HIGH)
                .minWorkmanshipDays(7)
                .maxWorkmanshipDays(90)
                .defaultWorkmanshipDays(30)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();

        when(categoryRepository.findById(id)).thenReturn(Optional.of(existing));
        when(categoryRepository.saveAndFlush(any(ServiceCategoryEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(requirementRepository.findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(id))
                .thenReturn(List.of());
        when(mediaAdapter.reserveMediaIdsAndEnqueueAttached(
                eq("admin-1"), eq(null), eq(MediaPurpose.PUBLIC_IMAGE),
                eq("SERVICE_CATEGORY"), eq(id), eq(List.of(newMediaId)), eq(List.of(oldMediaId)), any(Instant.class)))
                .thenReturn(List.of("https://cdn.example/new.png"));

        assertThatThrownBy(() -> service.updateCategory(
                id,
                new UpdateServiceCategoryRequest(
                        "OTHER_CODE", null, null, null, null, null, null, null, null, null, null, null, null, null),
                "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.CONFLICT.name());

        AdminServiceCategoryResponse replaced = service.updateCategory(
                id,
                new UpdateServiceCategoryRequest(
                        null, "Điện dân dụng Pro", null, newMediaId, null, null, null, null, null, null, null, false, null, null),
                "admin-1");
        assertThat(replaced.name()).isEqualTo("Điện dân dụng Pro");
        assertThat(replaced.thumbnailMediaId()).isEqualTo(newMediaId);
        assertThat(replaced.thumbnailUrl()).isEqualTo("https://cdn.example/new.png");
        verify(mediaAdapter).reserveMediaIdsAndEnqueueAttached(
                eq("admin-1"), eq(null), eq(MediaPurpose.PUBLIC_IMAGE),
                eq("SERVICE_CATEGORY"), eq(id), eq(List.of(newMediaId)), eq(List.of(oldMediaId)), any(Instant.class));

        AdminServiceCategoryResponse cleared = service.updateCategory(
                id,
                new UpdateServiceCategoryRequest(
                        null, null, null, null, null, null, null, null, null, null, null, true, null, null),
                "admin-1");
        assertThat(cleared.thumbnailMediaId()).isNull();
        assertThat(cleared.thumbnailUrl()).isNull();
        verify(mediaAdapter).enqueueDetached(
                eq("SERVICE_CATEGORY"), eq(id), eq(List.of(newMediaId)), any(Instant.class));

        AdminServiceCategoryResponse deactivated = service.updateCategoryStatus(id, false, null, "admin-1");
        assertThat(deactivated.active()).isFalse();
        assertThat(deactivated.id()).isEqualTo(id);
        assertThat(deactivated.code()).isEqualTo("ELECTRICAL_REPAIR");

        existing.setVersion(5L);
        assertThatThrownBy(() -> service.updateCategoryStatus(id, true, 4L, "admin-1"))
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);
    }

    @Test
    void listAdminCategoriesFiltersAndPaginates() {
        ServiceCategoryEntity cat = ServiceCategoryEntity.builder()
                .id(UUID.randomUUID())
                .code("PLUMBING")
                .name("Sửa chữa ống nước")
                .active(true)
                .riskLevel(CategoryRiskLevel.LOW)
                .displayOrder(4)
                .minWorkmanshipDays(7)
                .maxWorkmanshipDays(90)
                .defaultWorkmanshipDays(30)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();
        when(categoryRepository.searchAdmin(eq("ống"), eq(true), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(cat)));
        when(offeringRepository.countByCategoryCodes(List.of("PLUMBING")))
                .thenReturn(List.<Object[]>of(new Object[]{"PLUMBING", 3L}));
        when(requirementRepository.findByCategoryIdInOrderByDisplayOrderAscCreatedAtAsc(List.of(cat.getId())))
                .thenReturn(List.of());

        PageResponse<AdminServiceCategoryResponse> page = service.listAdminCategories("ống", true, 1, 20);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().getFirst().offeringCount()).isEqualTo(3L);
        assertThat(page.items().getFirst().referenced()).isTrue();
    }

    @Test
    void rejectsContradictoryRequiresQualificationWithoutMatchingRequirements() {
        when(categoryRepository.existsByCodeIgnoreCase("TEST_QUAL")).thenReturn(false);
        assertThatThrownBy(() -> service.createCategory(
                new CreateServiceCategoryRequest(
                        "TEST_QUAL", "Test", null, null, null, null, 1, true, true, 7, 30, 14, null, null),
                "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());

        UUID catId = UUID.randomUUID();
        when(categoryRepository.findById(catId)).thenReturn(Optional.of(ServiceCategoryEntity.builder()
                .id(catId)
                .code("PLUMBING")
                .name("Ống nước")
                .requiresQualification(false)
                .minWorkmanshipDays(7)
                .maxWorkmanshipDays(90)
                .defaultWorkmanshipDays(30)
                .build()));
        when(requirementRepository.findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(catId)).thenReturn(List.of());

        assertThatThrownBy(() -> service.updateCategory(
                catId,
                new UpdateServiceCategoryRequest(
                        null, null, null, null, null, null, null, true, null, null, null, null, null, null),
                "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());
    }

    @Test
    void updateCategoryIncrementsPolicyVersionAndDeactivatesIneligibleOfferingsWhenRequirementsChange() {
        UUID catId = UUID.randomUUID();
        UUID certTypeId = UUID.randomUUID();
        CredentialTypeEntity certType = CredentialTypeEntity.builder()
                .id(certTypeId)
                .code("ELEC_CERT")
                .name("Chứng chỉ điện")
                .defaultTargetScope(CredentialTargetScope.ORGANIZATION)
                .defaultRequiresExpiry(true)
                .active(true)
                .build();
        ServiceCategoryEntity existing = ServiceCategoryEntity.builder()
                .id(catId)
                .code("ELECTRICAL_REPAIR")
                .name("Sửa điện")
                .active(true)
                .requiresQualification(false)
                .riskLevel(CategoryRiskLevel.LOW)
                .policyVersion(1)
                .minWorkmanshipDays(7)
                .maxWorkmanshipDays(90)
                .defaultWorkmanshipDays(30)
                .build();
        when(categoryRepository.findById(catId)).thenReturn(Optional.of(existing));
        when(categoryRepository.saveAndFlush(any(ServiceCategoryEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(credentialTypeRepository.findAllById(any())).thenReturn(List.of(certType));
        when(requirementRepository.findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(catId)).thenReturn(List.of());
        when(requirementRepository.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));

        // Metadata-only change keeps policyVersion = 1 without deactivating offerings
        AdminServiceCategoryResponse metaOnly = service.updateCategory(
                catId,
                new UpdateServiceCategoryRequest(
                        null, "Sửa điện dân dụng", null, null, null, null, null, null, null, null, null, null, null, null),
                "admin-1");
        assertThat(metaOnly.policyVersion()).isEqualTo(1);
        verifyNoInteractions(reconciliationService);

        // Adding required qualification increments policyVersion -> 2 and re-evaluates active offerings
        AdminServiceCategoryResponse stricter = service.updateCategory(
                catId,
                new UpdateServiceCategoryRequest(
                        null, null, null, null, null, null, null, null, null, null, null, null,
                        CategoryRiskLevel.HIGH,
                        List.of(new CategoryRequirementInput(certTypeId, CredentialTargetScope.ORGANIZATION, true, true, 1))),
                "admin-1");
        assertThat(stricter.policyVersion()).isEqualTo(2);
        assertThat(stricter.requiresQualification()).isTrue();
        verify(reconciliationService).reconcileCategoryOfferings(
                eq("ELECTRICAL_REPAIR"), eq("CATEGORY_POLICY_UPDATED"), eq(2), any(Instant.class));
        verify(entityManager).lock(existing, LockModeType.OPTIMISTIC_FORCE_INCREMENT);
    }

    @Test
    void semanticNoOpRequirementReorderDoesNotIncrementPolicyVersionAndStaleVersionThrowsConflict() {
        UUID catId = UUID.randomUUID();
        UUID certTypeA = UUID.randomUUID();
        UUID certTypeB = UUID.randomUUID();
        CredentialTypeEntity typeA = CredentialTypeEntity.builder()
                .id(certTypeA).code("TYPE_A").name("Type A")
                .defaultTargetScope(CredentialTargetScope.ORGANIZATION).defaultRequiresExpiry(true).active(true).build();
        CredentialTypeEntity typeB = CredentialTypeEntity.builder()
                .id(certTypeB).code("TYPE_B").name("Type B")
                .defaultTargetScope(CredentialTargetScope.ORGANIZATION).defaultRequiresExpiry(false).active(true).build();
        ServiceCategoryEntity existing = ServiceCategoryEntity.builder()
                .id(catId)
                .code("HVAC_CARE")
                .name("Bảo dưỡng điều hòa")
                .active(true)
                .requiresQualification(true)
                .riskLevel(CategoryRiskLevel.HIGH)
                .policyVersion(3)
                .version(5L)
                .minWorkmanshipDays(7)
                .maxWorkmanshipDays(90)
                .defaultWorkmanshipDays(30)
                .build();
        CategoryRequirementEntity existingReqA = CategoryRequirementEntity.builder()
                .id(UUID.randomUUID()).categoryId(catId).credentialType(typeA)
                .targetScope(CredentialTargetScope.ORGANIZATION).required(true).requiresExpiry(true).displayOrder(1).build();
        CategoryRequirementEntity existingReqB = CategoryRequirementEntity.builder()
                .id(UUID.randomUUID()).categoryId(catId).credentialType(typeB)
                .targetScope(CredentialTargetScope.ORGANIZATION).required(true).requiresExpiry(false).displayOrder(2).build();

        when(categoryRepository.findById(catId)).thenReturn(Optional.of(existing));
        when(categoryRepository.saveAndFlush(any(ServiceCategoryEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(credentialTypeRepository.findAllById(any())).thenReturn(List.of(typeA, typeB));
        when(requirementRepository.findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(catId))
                .thenReturn(List.of(existingReqA, existingReqB));
        when(requirementRepository.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));

        // Reordering only displayOrder is a semantic policy no-op -> policyVersion stays 3 and no reconciliation fires
        AdminServiceCategoryResponse reordered = service.updateCategory(
                catId,
                new UpdateServiceCategoryRequest(
                        null, null, null, null, null, null, null, null, null, null, null, null, null,
                        List.of(
                                new CategoryRequirementInput(certTypeB, CredentialTargetScope.ORGANIZATION, true, false, 1),
                                new CategoryRequirementInput(certTypeA, CredentialTargetScope.ORGANIZATION, true, true, 2)),
                        5L),
                "admin-1");
        assertThat(reordered.policyVersion()).isEqualTo(3);
        assertThat(reordered.version()).isEqualTo(5L);
        verify(entityManager).lock(existing, LockModeType.OPTIMISTIC_FORCE_INCREMENT);
        verifyNoInteractions(reconciliationService);

        // Stale version fails fast with ObjectOptimisticLockingFailureException
        assertThatThrownBy(() -> service.updateCategory(
                catId,
                new UpdateServiceCategoryRequest(
                        null, "Stale edit", null, null, null, null, null, null, null, null, null, null, null, null, 4L),
                "admin-1"))
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);
    }
}
