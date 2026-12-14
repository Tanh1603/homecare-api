package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.DomainException;
import com.homecare.provider.entity.CategoryRequirementEntity;
import com.homecare.provider.entity.CategoryRiskLevel;
import com.homecare.provider.entity.CredentialDocumentEntity;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.CredentialTypeEntity;
import com.homecare.provider.entity.EffectiveRequirementStatus;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.repository.CategoryRequirementRepository;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.TechnicianRepository;
import com.homecare.provider.service.QualificationEligibilityService.CategoryEligibilityResponse;
import com.homecare.provider.service.QualificationEligibilityService.TechnicianCategoryQualification;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class QualificationEligibilityServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-03T12:00:00Z");

    private ServiceCategoryRepository categoryRepository;
    private CategoryRequirementRepository requirementRepository;
    private CredentialRepository credentialRepository;
    private CredentialDocumentRepository documentRepository;
    private ProviderRepository providerRepository;
    private TechnicianRepository technicianRepository;
    private QualificationEligibilityService service;

    private UUID providerId;
    private ServiceCategoryEntity electricalCategory;
    private ServiceCategoryEntity solarCategory;
    private CredentialTypeEntity electricalCertType;

    @BeforeEach
    void setUp() {
        categoryRepository = mock(ServiceCategoryRepository.class);
        requirementRepository = mock(CategoryRequirementRepository.class);
        credentialRepository = mock(CredentialRepository.class);
        documentRepository = mock(CredentialDocumentRepository.class);
        providerRepository = mock(ProviderRepository.class);
        technicianRepository = mock(TechnicianRepository.class);
        Clock fixedClock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        service = new QualificationEligibilityService(
                categoryRepository, requirementRepository, credentialRepository,
                documentRepository, providerRepository, technicianRepository, fixedClock);

        providerId = UUID.randomUUID();
        when(providerRepository.findById(providerId))
                .thenReturn(Optional.of(ProviderEntity.builder().id(providerId).organizationId(providerId).build()));

        electricalCertType = CredentialTypeEntity.builder()
                .id(UUID.randomUUID())
                .code("ELECTRICAL_SAFETY_CERT")
                .name("Chứng chỉ an toàn điện")
                .defaultTargetScope(CredentialTargetScope.ORGANIZATION)
                .defaultRequiresExpiry(true)
                .active(true)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();

        electricalCategory = ServiceCategoryEntity.builder()
                .id(UUID.randomUUID())
                .code("ELECTRICAL_REPAIR")
                .name("Sửa chữa điện dân dụng")
                .riskLevel(CategoryRiskLevel.HIGH)
                .requiresQualification(true)
                .active(true)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();

        solarCategory = ServiceCategoryEntity.builder()
                .id(UUID.randomUUID())
                .code("SOLAR_PANEL_CARE")
                .name("Bảo trì điện mặt trời")
                .riskLevel(CategoryRiskLevel.MEDIUM)
                .requiresQualification(true)
                .active(true)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();
    }

    @Test
    void lowRiskCategoryWithoutRequirementsIsEligible() {
        ServiceCategoryEntity plumbing = ServiceCategoryEntity.builder()
                .id(UUID.randomUUID())
                .code("PLUMBING")
                .name("Ống nước")
                .riskLevel(CategoryRiskLevel.LOW)
                .requiresQualification(false)
                .active(true)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();
        when(categoryRepository.findByCodeIgnoreCase("PLUMBING")).thenReturn(Optional.of(plumbing));
        when(requirementRepository.findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(plumbing.getId()))
                .thenReturn(List.of());

        CategoryEligibilityResponse result = service.evaluateCategory(providerId, plumbing);

        assertThat(result.eligible()).isTrue();
        assertThat(result.requirements()).isEmpty();
        assertThat(service.isEligible(providerId, "PLUMBING")).isTrue();
    }

    @Test
    void expiredOrMissingExpiryCredentialFailsRuntimeEligibility() {
        CategoryRequirementEntity req = CategoryRequirementEntity.builder()
                .id(UUID.randomUUID())
                .categoryId(electricalCategory.getId())
                .credentialType(electricalCertType)
                .targetScope(CredentialTargetScope.ORGANIZATION)
                .required(true)
                .requiresExpiry(true)
                .displayOrder(1)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();
        when(categoryRepository.findByCodeIgnoreCase("ELECTRICAL_REPAIR")).thenReturn(Optional.of(electricalCategory));
        when(requirementRepository.findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(electricalCategory.getId()))
                .thenReturn(List.of(req));

        // Case 1: Missing
        when(credentialRepository.findByOwnerTypeAndOwnerIdOrderByUpdatedAtDescCreatedAtDesc(
                CredentialTargetScope.ORGANIZATION, providerId))
                .thenReturn(List.of());
        CategoryEligibilityResponse missing = service.evaluateCategory(providerId, electricalCategory);
        assertThat(missing.eligible()).isFalse();
        assertThat(missing.requirements()).singleElement()
                .extracting(r -> r.effectiveStatus())
                .isEqualTo(EffectiveRequirementStatus.MISSING);
        assertThatThrownBy(() -> service.assertEligible(providerId, "ELECTRICAL_REPAIR"))
                .isInstanceOf(DomainException.class);

        // Case 2: Expired (expiresAt <= now even if status == VERIFIED)
        CredentialEntity expiredCred = CredentialEntity.builder()
                .id(UUID.randomUUID())
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(providerId)
                .credentialType(electricalCertType)
                .status(CredentialStatus.VERIFIED)
                .expiresAt(FIXED_NOW.minusSeconds(60))
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();
        when(credentialRepository.findByOwnerTypeAndOwnerIdOrderByUpdatedAtDescCreatedAtDesc(
                CredentialTargetScope.ORGANIZATION, providerId))
                .thenReturn(List.of(expiredCred));
        when(documentRepository.findByCredentialIdInOrderByCreatedAtAsc(List.of(expiredCred.getId())))
                .thenReturn(List.of(CredentialDocumentEntity.builder()
                        .id(UUID.randomUUID())
                        .credentialId(expiredCred.getId())
                        .mediaId(UUID.randomUUID())
                        .fileName("cert.pdf")
                        .createdAt(FIXED_NOW)
                        .build()));

        CategoryEligibilityResponse expired = service.evaluateCategory(providerId, electricalCategory);
        assertThat(expired.eligible()).isFalse();
        assertThat(expired.requirements().getFirst().effectiveStatus()).isEqualTo(EffectiveRequirementStatus.EXPIRED);

        // Case 3: VERIFIED without expiresAt when requiresExpiry = true -> EXPIRED / ineligible
        expiredCred.setExpiresAt(null);
        CategoryEligibilityResponse noExpiry = service.evaluateCategory(providerId, electricalCategory);
        assertThat(noExpiry.eligible()).isFalse();
        assertThat(noExpiry.requirements().getFirst().effectiveStatus()).isEqualTo(EffectiveRequirementStatus.EXPIRED);
    }

    @Test
    void verifiedUnexpiredCredentialIsReusedAcrossMultipleCategoriesAndOptionalDoesNotBlock() {
        CredentialTypeEntity optionalInsurance = CredentialTypeEntity.builder()
                .id(UUID.randomUUID())
                .code("LIABILITY_INSURANCE")
                .name("Bảo hiểm trách nhiệm")
                .defaultTargetScope(CredentialTargetScope.ORGANIZATION)
                .defaultRequiresExpiry(true)
                .active(true)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();

        CategoryRequirementEntity elecReq = CategoryRequirementEntity.builder()
                .id(UUID.randomUUID())
                .categoryId(electricalCategory.getId())
                .credentialType(electricalCertType)
                .targetScope(CredentialTargetScope.ORGANIZATION)
                .required(true)
                .requiresExpiry(true)
                .displayOrder(1)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();
        CategoryRequirementEntity solarElecReq = CategoryRequirementEntity.builder()
                .id(UUID.randomUUID())
                .categoryId(solarCategory.getId())
                .credentialType(electricalCertType)
                .targetScope(CredentialTargetScope.ORGANIZATION)
                .required(true)
                .requiresExpiry(true)
                .displayOrder(1)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();
        CategoryRequirementEntity solarInsReq = CategoryRequirementEntity.builder()
                .id(UUID.randomUUID())
                .categoryId(solarCategory.getId())
                .credentialType(optionalInsurance)
                .targetScope(CredentialTargetScope.ORGANIZATION)
                .required(false)
                .requiresExpiry(false)
                .displayOrder(2)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();

        CredentialEntity verifiedElecCred = CredentialEntity.builder()
                .id(UUID.randomUUID())
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(providerId)
                .credentialType(electricalCertType)
                .status(CredentialStatus.VERIFIED)
                .expiresAt(FIXED_NOW.plusSeconds(86400))
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();

        when(categoryRepository.findByCodeIgnoreCase("ELECTRICAL_REPAIR")).thenReturn(Optional.of(electricalCategory));
        when(categoryRepository.findByCodeIgnoreCase("SOLAR_PANEL_CARE")).thenReturn(Optional.of(solarCategory));
        when(requirementRepository.findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(electricalCategory.getId()))
                .thenReturn(List.of(elecReq));
        when(requirementRepository.findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(solarCategory.getId()))
                .thenReturn(List.of(solarElecReq, solarInsReq));
        when(credentialRepository.findByOwnerTypeAndOwnerIdOrderByUpdatedAtDescCreatedAtDesc(
                CredentialTargetScope.ORGANIZATION, providerId))
                .thenReturn(List.of(verifiedElecCred));
        when(documentRepository.findByCredentialIdInOrderByCreatedAtAsc(List.of(verifiedElecCred.getId())))
                .thenReturn(List.of(CredentialDocumentEntity.builder()
                        .id(UUID.randomUUID())
                        .credentialId(verifiedElecCred.getId())
                        .mediaId(UUID.randomUUID())
                        .fileName("elec.pdf")
                        .createdAt(FIXED_NOW)
                        .build()));

        assertThat(service.isEligible(providerId, "ELECTRICAL_REPAIR")).isTrue();
        CategoryEligibilityResponse solarEval = service.evaluateCategory(providerId, solarCategory);
        assertThat(solarEval.eligible()).isTrue();
        assertThat(solarEval.requirements()).hasSize(2);
        assertThat(solarEval.requirements().get(0).effectiveStatus()).isEqualTo(EffectiveRequirementStatus.VERIFIED);
        assertThat(solarEval.requirements().get(1).effectiveStatus()).isEqualTo(EffectiveRequirementStatus.MISSING);
        assertThat(solarEval.requirements().get(1).satisfied()).isTrue();
    }

    @Test
    void twoTierTechnicianRequirementNeedsSingleMatchingActiveTechWithAllRequiredCertsAndEmptyPolicyFailsClosed() {
        CredentialTypeEntity secondTechType = CredentialTypeEntity.builder()
                .id(UUID.randomUUID())
                .code("HIGH_ALTITUDE_CERT")
                .name("Chứng chỉ làm việc trên cao")
                .defaultTargetScope(CredentialTargetScope.TECHNICIAN)
                .defaultRequiresExpiry(true)
                .active(true)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();
        CategoryRequirementEntity techReq1 = CategoryRequirementEntity.builder()
                .id(UUID.randomUUID())
                .categoryId(electricalCategory.getId())
                .credentialType(electricalCertType)
                .targetScope(CredentialTargetScope.TECHNICIAN)
                .required(true)
                .requiresExpiry(true)
                .displayOrder(1)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();
        CategoryRequirementEntity techReq2 = CategoryRequirementEntity.builder()
                .id(UUID.randomUUID())
                .categoryId(electricalCategory.getId())
                .credentialType(secondTechType)
                .targetScope(CredentialTargetScope.TECHNICIAN)
                .required(true)
                .requiresExpiry(true)
                .displayOrder(2)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();

        when(requirementRepository.findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(electricalCategory.getId()))
                .thenReturn(List.of(techReq1, techReq2));

        // 0 matching active technicians -> ineligible
        when(technicianRepository.findByProviderIdAndStatus(providerId, EntityStatus.ACTIVE.name()))
                .thenReturn(List.of());
        CategoryEligibilityResponse noTech = service.evaluateCategory(providerId, electricalCategory);
        assertThat(noTech.eligible()).isFalse();
        assertThat(noTech.requirements().getFirst().effectiveStatus()).isEqualTo(EffectiveRequirementStatus.MISSING);

        // Split certs across 2 technicians: Tech1 holds cert1, Tech2 holds cert2 -> STILL ineligible!
        UUID tech1Id = UUID.randomUUID();
        UUID tech2Id = UUID.randomUUID();
        Technician tech1 = Technician.builder().id(tech1Id).providerId(providerId).profileId("t1")
                .fullName("KTV 1").specialties("ELECTRICAL_REPAIR").status("ACTIVE").createdAt(FIXED_NOW).build();
        Technician tech2 = Technician.builder().id(tech2Id).providerId(providerId).profileId("t2")
                .fullName("KTV 2").specialties("ELECTRICAL_REPAIR").status("ACTIVE").createdAt(FIXED_NOW).build();
        when(technicianRepository.findByProviderIdAndStatus(providerId, EntityStatus.ACTIVE.name()))
                .thenReturn(List.of(tech1, tech2));

        CredentialEntity cred1 = CredentialEntity.builder()
                .id(UUID.randomUUID()).ownerType(CredentialTargetScope.TECHNICIAN).ownerId(tech1Id)
                .credentialType(electricalCertType).status(CredentialStatus.VERIFIED)
                .expiresAt(FIXED_NOW.plusSeconds(86400)).build();
        CredentialEntity cred2 = CredentialEntity.builder()
                .id(UUID.randomUUID()).ownerType(CredentialTargetScope.TECHNICIAN).ownerId(tech2Id)
                .credentialType(secondTechType).status(CredentialStatus.VERIFIED)
                .expiresAt(FIXED_NOW.plusSeconds(86400)).build();
        when(credentialRepository.findByOwnerTypeAndOwnerIdInOrderByUpdatedAtDescCreatedAtDesc(
                CredentialTargetScope.TECHNICIAN, Set.of(tech1Id, tech2Id)))
                .thenReturn(List.of(cred1, cred2));
        when(documentRepository.findByCredentialIdInOrderByCreatedAtAsc(any()))
                .thenReturn(List.of(
                        CredentialDocumentEntity.builder().id(UUID.randomUUID()).credentialId(cred1.getId())
                                .mediaId(UUID.randomUUID()).fileName("c1.pdf").createdAt(FIXED_NOW).build(),
                        CredentialDocumentEntity.builder().id(UUID.randomUUID()).credentialId(cred2.getId())
                                .mediaId(UUID.randomUUID()).fileName("c2.pdf").createdAt(FIXED_NOW).build()));

        CategoryEligibilityResponse splitCerts = service.evaluateCategory(providerId, electricalCategory);
        assertThat(splitCerts.eligible()).isFalse();
        assertThat(splitCerts.blockingReason()).contains("đạt đủ tất cả chứng chỉ bắt buộc");

        // Now give Tech1 the 2nd cert too -> eligible!
        CredentialEntity cred1Second = CredentialEntity.builder()
                .id(UUID.randomUUID()).ownerType(CredentialTargetScope.TECHNICIAN).ownerId(tech1Id)
                .credentialType(secondTechType).status(CredentialStatus.VERIFIED)
                .expiresAt(FIXED_NOW.plusSeconds(86400)).build();
        when(credentialRepository.findByOwnerTypeAndOwnerIdInOrderByUpdatedAtDescCreatedAtDesc(
                CredentialTargetScope.TECHNICIAN, Set.of(tech1Id, tech2Id)))
                .thenReturn(List.of(cred1, cred1Second, cred2));
        when(documentRepository.findByCredentialIdInOrderByCreatedAtAsc(any()))
                .thenReturn(List.of(
                        CredentialDocumentEntity.builder().id(UUID.randomUUID()).credentialId(cred1.getId())
                                .mediaId(UUID.randomUUID()).fileName("c1.pdf").createdAt(FIXED_NOW).build(),
                        CredentialDocumentEntity.builder().id(UUID.randomUUID()).credentialId(cred1Second.getId())
                                .mediaId(UUID.randomUUID()).fileName("c1b.pdf").createdAt(FIXED_NOW).build(),
                        CredentialDocumentEntity.builder().id(UUID.randomUUID()).credentialId(cred2.getId())
                                .mediaId(UUID.randomUUID()).fileName("c2.pdf").createdAt(FIXED_NOW).build()));

        CategoryEligibilityResponse satisfied = service.evaluateCategory(providerId, electricalCategory);
        assertThat(satisfied.eligible()).isTrue();

        // Direct single-technician qualification evaluation matches Tech1 true and Tech2 false
        when(categoryRepository.findByCodeIgnoreCase("ELECTRICAL_REPAIR")).thenReturn(Optional.of(electricalCategory));
        when(credentialRepository.findByOwnerTypeAndOwnerIdOrderByUpdatedAtDescCreatedAtDesc(
                CredentialTargetScope.TECHNICIAN, tech1Id)).thenReturn(List.of(cred1, cred1Second));
        when(credentialRepository.findByOwnerTypeAndOwnerIdOrderByUpdatedAtDescCreatedAtDesc(
                CredentialTargetScope.TECHNICIAN, tech2Id)).thenReturn(List.of(cred2));

        TechnicianCategoryQualification t1Eval = service.evaluateTechnicianForCategory(tech1, "ELECTRICAL_REPAIR", FIXED_NOW);
        TechnicianCategoryQualification t2Eval = service.evaluateTechnicianForCategory(tech2, "ELECTRICAL_REPAIR", FIXED_NOW);
        assertThat(t1Eval.qualified()).isTrue();
        assertThat(t2Eval.qualified()).isFalse();

        // Missing policy still fails closed
        when(requirementRepository.findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(electricalCategory.getId()))
                .thenReturn(List.of());
        electricalCategory.setPolicyVersion(3);
        CategoryEligibilityResponse emptyPolicyBlocked = service.evaluateCategory(providerId, electricalCategory);
        assertThat(emptyPolicyBlocked.eligible()).isFalse();
        assertThat(emptyPolicyBlocked.policyVersion()).isEqualTo(3);

        // Unknown / blank category fails closed, while valid category without mandatory tech requirements qualifies
        when(categoryRepository.findByCodeIgnoreCase("UNKNOWN_CAT")).thenReturn(Optional.empty());
        assertThat(service.evaluateTechnicianForCategory(tech1, "", FIXED_NOW).qualified()).isFalse();
        assertThat(service.evaluateTechnicianForCategory(tech1, "UNKNOWN_CAT", FIXED_NOW).qualified()).isFalse();
        assertThat(service.evaluateTechniciansQualifiedForCategory(List.of(tech1), "", FIXED_NOW).get(tech1Id))
                .isFalse();
        assertThat(service.evaluateTechniciansQualifiedForCategory(List.of(tech1), "UNKNOWN_CAT", FIXED_NOW).get(tech1Id))
                .isFalse();

        ServiceCategoryEntity plumbing = ServiceCategoryEntity.builder()
                .id(UUID.randomUUID())
                .code("PLUMBING")
                .name("Ống nước")
                .riskLevel(CategoryRiskLevel.LOW)
                .requiresQualification(false)
                .active(true)
                .createdAt(FIXED_NOW)
                .updatedAt(FIXED_NOW)
                .build();
        when(categoryRepository.findByCodeIgnoreCase("PLUMBING")).thenReturn(Optional.of(plumbing));
        when(requirementRepository.findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(plumbing.getId()))
                .thenReturn(List.of());
        assertThat(service.evaluateTechnicianForCategory(tech2, "PLUMBING", FIXED_NOW).qualified()).isTrue();
        assertThat(service.evaluateTechniciansQualifiedForCategory(List.of(tech2), "PLUMBING", FIXED_NOW).get(tech2Id))
                .isTrue();
    }
}
