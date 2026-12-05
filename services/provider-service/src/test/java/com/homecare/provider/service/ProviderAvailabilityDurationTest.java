package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homecare.common.domain.EntityStatus;
import com.homecare.provider.config.ProviderScheduleProperties;
import com.homecare.provider.entity.CompatibilityMode;
import com.homecare.provider.entity.InspectionFeePolicy;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.ScheduleWindow;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.ServiceCoverageAreaEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.entity.ServicePriceType;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.organization.entity.OrganizationEntity;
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
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

class ProviderAvailabilityDurationTest {

    @Test
    void previewChecksScheduleForAuthoritativeOfferingDuration() {
        Instant now = Instant.parse("2026-12-05T00:00:00Z");
        Instant start = now.plus(5, ChronoUnit.HOURS);
        UUID offeringId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID technicianId = UUID.randomUUID();

        ProviderRepository providers = mock(ProviderRepository.class);
        ServiceOfferingRepository offerings = mock(ServiceOfferingRepository.class);
        ServiceCoverageAreaRepository coverage = mock(ServiceCoverageAreaRepository.class);
        TechnicianRepository technicians = mock(TechnicianRepository.class);
        ScheduleWindowRepository windows = mock(ScheduleWindowRepository.class);
        TechnicianAllocationRepository allocations = mock(TechnicianAllocationRepository.class);
        QualificationEligibilityService eligibility = mock(QualificationEligibilityService.class);
        ScheduleReconciliationService scheduleTime = mock(ScheduleReconciliationService.class);

        ProviderDomainService service = new ProviderDomainService(
                providers, offerings, coverage, technicians, windows, allocations,
                mock(ProviderAllocationOperationRepository.class), mock(OrganizationRepository.class),
                mock(OrganizationMemberRepository.class), mock(ProviderAccessPolicy.class),
                mock(PlatformTransactionManager.class), eligibility,
                mock(OfferingEligibilityReconciliationService.class), mock(PlatformGovernanceService.class),
                mock(ProviderOutboxEventRepository.class), new ObjectMapper(), scheduleTime,
                mock(ScheduleExceptionRepository.class), mock(WeeklyScheduleRuleRepository.class),
                mock(TechnicianScheduleAuditRepository.class), mock(ProviderMediaAdapter.class),
                mock(ServiceCategoryService.class), mock(ServiceCategoryRepository.class),
                mock(ServiceCategoryFieldRepository.class), mock(DynamicOfferingAttributeValidator.class),
                mock(DeviceCompatibilityEvaluator.class), new ProviderScheduleProperties(),
                Clock.fixed(now, ZoneOffset.UTC));

        ServiceOffering offering = ServiceOffering.builder()
                .id(offeringId).providerId(providerId).name("AC clean").category("AC")
                .active(true).publicationStatus(PublicationStatus.PUBLISHED)
                .estimatedDurationMinutes(60).priceType(ServicePriceType.FIXED).basePrice(100L)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE).compatibilityMode(CompatibilityMode.NOT_APPLICABLE)
                .build();
        Technician technician = Technician.builder()
                .id(technicianId).providerId(providerId).status(EntityStatus.ACTIVE.name())
                .fullName("Tech").specialties("AC").isOnline(true).build();
        when(offerings.findById(offeringId)).thenReturn(Optional.of(offering));
        when(providers.findById(providerId)).thenReturn(Optional.of(
                ProviderEntity.builder().id(providerId).status(EntityStatus.ACTIVE.name()).build()));
        when(eligibility.isEligibleAt(providerId, "AC", now)).thenReturn(true);
        when(eligibility.evaluateTechniciansQualifiedForCategory(List.of(technician), "AC", now))
                .thenReturn(Map.of(technicianId, true));
        when(technicians.findByProviderIdAndStatus(providerId, EntityStatus.ACTIVE.name()))
                .thenReturn(List.of(technician));
        when(coverage.findByServiceOfferingIdAndActiveTrueOrderByLevelAscLocationCodeAsc(offeringId))
                .thenReturn(List.of(ServiceCoverageAreaEntity.builder()
                        .serviceOfferingId(offeringId).providerId(providerId).level("PROVINCE")
                        .locationCode("79").active(true).build()));
        when(allocations.findActiveOverlapping(technicianId, start, start.plus(60, ChronoUnit.MINUTES)))
                .thenReturn(List.of());
        when(windows.findAvailableCovering(technicianId, start, start.plus(60, ChronoUnit.MINUTES)))
                .thenReturn(List.of(mock(ScheduleWindow.class)));
        when(scheduleTime.now()).thenReturn(now);

        var preview = service.previewOfferingAvailability(
                offeringId, "79", "", start, start.plus(10, ChronoUnit.MINUTES),
                "AC", "", "", "", true);

        assertThat(preview.status()).isEqualTo("AVAILABLE");
        verify(windows).findAvailableCovering(technicianId, start, start.plus(60, ChronoUnit.MINUTES));
    }
}
