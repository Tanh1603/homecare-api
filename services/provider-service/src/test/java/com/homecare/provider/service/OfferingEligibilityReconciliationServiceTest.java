package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homecare.provider.entity.CategoryRequirementEntity;
import com.homecare.provider.entity.CategoryRiskLevel;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.CredentialTypeEntity;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.repository.CategoryRequirementRepository;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.repository.TechnicianRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OfferingEligibilityReconciliationServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-03T12:00:00Z");

    private ServiceCategoryRepository categoryRepository;
    private CategoryRequirementRepository requirementRepository;
    private CredentialRepository credentialRepository;
    private CredentialDocumentRepository documentRepository;
    private ProviderRepository providerRepository;
    private TechnicianRepository technicianRepository;
    private ServiceOfferingRepository offeringRepository;
    private ProviderOutboxPublisher outboxPublisher;
    private OfferingEligibilityReconciliationService reconciliationService;

    @BeforeEach
    void setUp() {
        categoryRepository = mock(ServiceCategoryRepository.class);
        requirementRepository = mock(CategoryRequirementRepository.class);
        credentialRepository = mock(CredentialRepository.class);
        documentRepository = mock(CredentialDocumentRepository.class);
        providerRepository = mock(ProviderRepository.class);
        technicianRepository = mock(TechnicianRepository.class);
        offeringRepository = mock(ServiceOfferingRepository.class);
        outboxPublisher = mock(ProviderOutboxPublisher.class);

        QualificationEligibilityService eligibilityService = new QualificationEligibilityService(
                categoryRepository,
                requirementRepository,
                credentialRepository,
                documentRepository,
                providerRepository,
                technicianRepository,
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
        reconciliationService = new OfferingEligibilityReconciliationService(
                eligibilityService,
                offeringRepository,
                outboxPublisher);
    }

    @Test
    void batchReconcilesTenActiveOfferingsInSameCategoryWithoutPerOfferingQueries() {
        UUID providerId = UUID.randomUUID();
        UUID catId = UUID.randomUUID();
        UUID typeId = UUID.randomUUID();

        CredentialTypeEntity certType = CredentialTypeEntity.builder()
                .id(typeId)
                .code("ELECTRICAL_CERT")
                .name("Chứng chỉ điện")
                .defaultTargetScope(CredentialTargetScope.ORGANIZATION)
                .defaultRequiresExpiry(true)
                .active(true)
                .build();
        ServiceCategoryEntity category = ServiceCategoryEntity.builder()
                .id(catId)
                .code("ELECTRICAL_REPAIR")
                .name("Sửa điện")
                .riskLevel(CategoryRiskLevel.HIGH)
                .requiresQualification(true)
                .active(true)
                .policyVersion(2)
                .build();
        CategoryRequirementEntity requirement = CategoryRequirementEntity.builder()
                .id(UUID.randomUUID())
                .categoryId(catId)
                .credentialType(certType)
                .targetScope(CredentialTargetScope.ORGANIZATION)
                .required(true)
                .requiresExpiry(true)
                .displayOrder(1)
                .build();

        List<ServiceOffering> tenOfferings = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tenOfferings.add(ServiceOffering.builder()
                    .id(UUID.randomUUID())
                    .providerId(providerId)
                    .name("Gói điện #" + i)
                    .category("ELECTRICAL_REPAIR")
                    .active(true)
                    .build());
        }

        when(offeringRepository.findByProviderIdAndActiveTrue(providerId)).thenReturn(tenOfferings);
        when(categoryRepository.findByCodeIn(anyCollection())).thenReturn(List.of(category));
        when(requirementRepository.findByCategoryIdInOrderByDisplayOrderAscCreatedAtAsc(anyList()))
                .thenReturn(List.of(requirement));
        when(providerRepository.findAllById(anyCollection()))
                .thenReturn(List.of(ProviderEntity.builder().id(providerId).organizationId(providerId).build()));
        when(credentialRepository.findByOwnerTypeAndOwnerIdInOrderByUpdatedAtDescCreatedAtDesc(
                eq(CredentialTargetScope.ORGANIZATION), anyCollection()))
                .thenReturn(List.of());
        when(outboxPublisher.resolveServiceManagerRecipients(providerId))
                .thenReturn(List.of("owner-1", "admin-1"));

        int deactivated = reconciliationService.reconcileProviderOfferings(
                providerId, "CREDENTIAL_EXPIRED", FIXED_NOW);

        assertThat(deactivated).isEqualTo(10);
        assertThat(tenOfferings).allSatisfy(o -> assertThat(o.isActive()).isFalse());

        // Proves constant O(1) batch query fan-out regardless of offering count
        verify(categoryRepository, times(1)).findByCodeIn(anyCollection());
        verify(requirementRepository, times(1)).findByCategoryIdInOrderByDisplayOrderAscCreatedAtAsc(anyList());
        verify(providerRepository, times(1)).findAllById(anyCollection());
        verify(credentialRepository, times(1))
                .findByOwnerTypeAndOwnerIdInOrderByUpdatedAtDescCreatedAtDesc(
                        eq(CredentialTargetScope.ORGANIZATION), anyCollection());
        verify(offeringRepository, times(1)).saveAll(tenOfferings);
        verify(outboxPublisher, times(1)).resolveServiceManagerRecipients(providerId);
        verify(outboxPublisher, times(10)).enqueueOfferingDeactivatedEvent(
                any(ServiceOffering.class),
                eq("CREDENTIAL_EXPIRED"),
                eq(null),
                eq(List.of("owner-1", "admin-1")),
                eq(FIXED_NOW));
    }
}
