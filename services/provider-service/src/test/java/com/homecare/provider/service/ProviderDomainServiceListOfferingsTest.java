package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homecare.provider.config.ProviderScheduleProperties;
import com.homecare.provider.dto.ProviderDtos.ServiceOfferingResponse;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.ServiceCoverageAreaEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.organization.entity.OrganizationEntity;
import com.homecare.provider.organization.entity.OrganizationStatus;
import com.homecare.provider.organization.repository.MerchantInstallAffiliationRepository;
import com.homecare.provider.organization.repository.OrganizationMemberRepository;
import com.homecare.provider.organization.repository.OrganizationRepository;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.repository.ProviderAllocationOperationRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ScheduleExceptionRepository;
import com.homecare.provider.repository.ScheduleWindowRepository;
import com.homecare.provider.repository.ServiceCategoryFieldRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceCoverageAreaRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.repository.TechnicianAllocationRepository;
import com.homecare.provider.repository.TechnicianRepository;
import com.homecare.provider.repository.TechnicianScheduleAuditRepository;
import com.homecare.provider.repository.WeeklyScheduleRuleRepository;
import com.homecare.provider.security.ProviderAccessPolicy;
import com.homecare.provider.service.QualificationEligibilityService.ProviderCategoryKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

class ProviderDomainServiceListOfferingsTest {

    @Test
    void listEligibleOfferingsEvaluatesDistinctPairsInOneBatchCallWithoutPerOfferingQueries() {
        Instant fixedNow = Instant.parse("2026-12-03T12:00:00Z");

        ProviderRepository providerRepository = mock(ProviderRepository.class);
        ServiceOfferingRepository offeringRepository = mock(ServiceOfferingRepository.class);
        ServiceCoverageAreaRepository coverageAreaRepository = mock(ServiceCoverageAreaRepository.class);
        OrganizationRepository organizationRepository = mock(OrganizationRepository.class);
        QualificationEligibilityService eligibilityService = mock(QualificationEligibilityService.class);
        ServiceCategoryRepository categoryRepository = mock(ServiceCategoryRepository.class);

        ProviderDomainService service = new ProviderDomainService(
                providerRepository,
                offeringRepository,
                coverageAreaRepository,
                mock(TechnicianRepository.class),
                mock(ScheduleWindowRepository.class),
                mock(TechnicianAllocationRepository.class),
                mock(ProviderAllocationOperationRepository.class),
                organizationRepository,
                mock(OrganizationMemberRepository.class),
                mock(ProviderAccessPolicy.class),
                mock(PlatformTransactionManager.class),
                eligibilityService,
                mock(OfferingEligibilityReconciliationService.class),
                mock(PlatformGovernanceService.class),
                mock(ProviderOutboxEventRepository.class), mock(ProviderOutboxPublisher.class),
                new ObjectMapper(),
                mock(ScheduleReconciliationService.class),
                mock(ScheduleExceptionRepository.class),
                mock(WeeklyScheduleRuleRepository.class),
                mock(TechnicianScheduleAuditRepository.class),
                mock(ProviderMediaAdapter.class),
                mock(ServiceCategoryService.class),
                categoryRepository,
                mock(ServiceCategoryFieldRepository.class),
                mock(DynamicOfferingAttributeValidator.class),
                mock(DeviceCompatibilityEvaluator.class),
                new ProviderScheduleProperties(),
                Clock.fixed(fixedNow, ZoneOffset.UTC),
                mock(MerchantInstallAffiliationRepository.class));

        UUID orgA = UUID.randomUUID();
        UUID orgB = UUID.randomUUID();
        ProviderEntity provA = ProviderEntity.builder()
                .id(orgA).organizationId(orgA).name("Org A").status("ACTIVE").ratingAvg(4.9).build();
        ProviderEntity provB = ProviderEntity.builder()
                .id(orgB).organizationId(orgB).name("Org B").status("ACTIVE").ratingAvg(4.5).build();

        ServiceCategoryEntity elecCat = ServiceCategoryEntity.builder()
                .id(UUID.randomUUID()).code("ELECTRICAL_REPAIR").name("Sửa điện").active(true).build();

        UUID off1 = UUID.randomUUID();
        UUID off2 = UUID.randomUUID();
        UUID off3 = UUID.randomUUID();
        UUID off4 = UUID.randomUUID();

        List<ServiceOffering> allActive = List.of(
                ServiceOffering.builder().id(off1).providerId(orgA).name("Điện A1").category("ELECTRICAL_REPAIR").active(true).build(),
                ServiceOffering.builder().id(off2).providerId(orgA).name("Điện A2").category("ELECTRICAL_REPAIR").active(true).build(),
                ServiceOffering.builder().id(off3).providerId(orgA).name("Điện A3").category("ELECTRICAL_REPAIR").active(true).build(),
                ServiceOffering.builder().id(off4).providerId(orgB).name("Điện B1").category("ELECTRICAL_REPAIR").active(true).build());

        when(offeringRepository.findAll()).thenReturn(allActive);
        when(providerRepository.findAllById(anyCollection())).thenReturn(List.of(provA, provB));
        when(organizationRepository.findAllById(anyCollection())).thenReturn(List.of(
                OrganizationEntity.builder().id(orgA).status(OrganizationStatus.APPROVED).build(),
                OrganizationEntity.builder().id(orgB).status(OrganizationStatus.APPROVED).build()));
        when(categoryRepository.findAll()).thenReturn(List.of(elecCat));
        when(eligibilityService.batchEvaluateEligibility(
                eq(Set.of(
                        new ProviderCategoryKey(orgA, "ELECTRICAL_REPAIR"),
                        new ProviderCategoryKey(orgB, "ELECTRICAL_REPAIR"))),
                eq(fixedNow)))
                .thenReturn(Map.of(
                        new ProviderCategoryKey(orgA, "ELECTRICAL_REPAIR"), true,
                        new ProviderCategoryKey(orgB, "ELECTRICAL_REPAIR"), false));
        when(coverageAreaRepository.findByServiceOfferingIdInAndActiveTrue(Set.of(off1, off2, off3)))
                .thenReturn(List.of(
                        ServiceCoverageAreaEntity.builder().serviceOfferingId(off1).providerId(orgA).level("PROVINCE").locationCode("79").active(true).build(),
                        ServiceCoverageAreaEntity.builder().serviceOfferingId(off2).providerId(orgA).level("PROVINCE").locationCode("79").active(true).build(),
                        ServiceCoverageAreaEntity.builder().serviceOfferingId(off3).providerId(orgA).level("PROVINCE").locationCode("01").active(true).build()));

        List<ServiceOfferingResponse> result = service.listEligibleOfferings("ELECTRICAL_REPAIR", "79", null);

        assertThat(result).extracting(ServiceOfferingResponse::id).containsExactlyInAnyOrder(off1, off2);
        verify(eligibilityService, times(1)).batchEvaluateEligibility(any(), eq(fixedNow));
        verify(eligibilityService, never()).isEligible(any(), any());
        verify(eligibilityService, never()).isEligibleAt(any(), any(), any());
        verify(organizationRepository, times(1)).findAllById(anyCollection());
        verify(organizationRepository, never()).findById(any());
    }
}
