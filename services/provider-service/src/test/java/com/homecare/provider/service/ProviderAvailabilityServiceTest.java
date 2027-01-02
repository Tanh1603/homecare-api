package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.provider.config.ProviderScheduleProperties;
import com.homecare.provider.dto.ProviderDtos.AvailabilityReason;
import com.homecare.provider.dto.ProviderDtos.ServiceAvailabilityResponse;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ScheduleWindow;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.ServiceCoverageAreaEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.entity.TechnicianAllocation;
import com.homecare.provider.exception.ProviderErrorCode;
import com.homecare.provider.organization.repository.OrganizationRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ScheduleExceptionRepository;
import com.homecare.provider.repository.ScheduleWindowRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceCoverageAreaRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.repository.TechnicianAllocationRepository;
import com.homecare.provider.repository.TechnicianRepository;
import com.homecare.provider.repository.WeeklyScheduleRuleRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.ObjectMapper;

class ProviderAvailabilityServiceTest {

    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Instant NOW = OffsetDateTime.parse("2027-01-02T09:00:00+07:00").toInstant();
    private static final LocalDate TOMORROW = LocalDate.of(2027, 1, 3);

    private ServiceOfferingRepository offeringRepository;
    private ServiceCategoryRepository categoryRepository;
    private ProviderRepository providerRepository;
    private OrganizationRepository organizationRepository;
    private ServiceCoverageAreaRepository coverageAreaRepository;
    private TechnicianRepository technicianRepository;
    private WeeklyScheduleRuleRepository weeklyRuleRepository;
    private ScheduleExceptionRepository exceptionRepository;
    private ScheduleWindowRepository scheduleWindowRepository;
    private TechnicianAllocationRepository allocationRepository;
    private QualificationEligibilityService qualificationEligibilityService;
    private ScheduleReconciliationService reconciliationService;
    private ProviderScheduleProperties scheduleProperties;
    private ProviderAvailabilityService service;

    private UUID serviceId;
    private UUID providerId;
    private UUID techId;
    private ServiceOffering offering;
    private ProviderEntity provider;
    private Technician technician;

    @BeforeEach
    void setUp() {
        offeringRepository = mock(ServiceOfferingRepository.class);
        categoryRepository = mock(ServiceCategoryRepository.class);
        providerRepository = mock(ProviderRepository.class);
        organizationRepository = mock(OrganizationRepository.class);
        coverageAreaRepository = mock(ServiceCoverageAreaRepository.class);
        technicianRepository = mock(TechnicianRepository.class);
        weeklyRuleRepository = mock(WeeklyScheduleRuleRepository.class);
        exceptionRepository = mock(ScheduleExceptionRepository.class);
        scheduleWindowRepository = mock(ScheduleWindowRepository.class);
        allocationRepository = mock(TechnicianAllocationRepository.class);
        qualificationEligibilityService = mock(QualificationEligibilityService.class);
        reconciliationService = mock(ScheduleReconciliationService.class);
        scheduleProperties = new ProviderScheduleProperties();

        when(reconciliationService.getHorizonDays()).thenReturn(30);
        when(weeklyRuleRepository.findByTechnicianIdInOrderByEffectiveFromAsc(anyList())).thenReturn(List.of());
        when(exceptionRepository.findByTechnicianIdInAndLocalDateBetweenOrderByLocalDateAscStartTimeAsc(
                anyList(), any(), any())).thenReturn(List.of());
        when(allocationRepository.findActiveByProviderOverlapping(any(), any(), any())).thenReturn(List.of());

        service = new ProviderAvailabilityService(
                offeringRepository,
                categoryRepository,
                providerRepository,
                organizationRepository,
                coverageAreaRepository,
                technicianRepository,
                weeklyRuleRepository,
                exceptionRepository,
                scheduleWindowRepository,
                allocationRepository,
                qualificationEligibilityService,
                reconciliationService,
                scheduleProperties,
                Clock.fixed(NOW, ZoneOffset.UTC));

        serviceId = UUID.randomUUID();
        providerId = UUID.randomUUID();
        techId = UUID.randomUUID();

        offering = ServiceOffering.builder()
                .id(serviceId)
                .providerId(providerId)
                .name("Vệ sinh máy lạnh")
                .category("AC_CLEANING_MAINTENANCE")
                .estimatedDurationMinutes(60)
                .active(true)
                .publicationStatus(PublicationStatus.PUBLISHED)
                .build();
        provider = ProviderEntity.builder()
                .id(providerId)
                .name("Điện Lạnh Gia Đình")
                .status("ACTIVE")
                .build();
        technician = Technician.builder()
                .id(techId)
                .providerId(providerId)
                .profileId("tech-profile-1")
                .fullName("Nguyễn Văn Thợ")
                .specialties("AC_CLEANING_MAINTENANCE")
                .status(EntityStatus.ACTIVE.name())
                .isOnline(true)
                .build();

        when(offeringRepository.findById(serviceId)).thenReturn(Optional.of(offering));
        when(categoryRepository.findByCodeIgnoreCase("AC_CLEANING_MAINTENANCE"))
                .thenReturn(Optional.of(ServiceCategoryEntity.builder()
                        .id(UUID.randomUUID())
                        .code("AC_CLEANING_MAINTENANCE")
                        .name("Vệ sinh máy lạnh")
                        .active(true)
                        .build()));
        when(providerRepository.findById(providerId)).thenReturn(Optional.of(provider));
        when(coverageAreaRepository.findByServiceOfferingIdAndActiveTrueOrderByLevelAscLocationCodeAsc(serviceId))
                .thenReturn(List.of(ServiceCoverageAreaEntity.builder()
                        .serviceOfferingId(serviceId)
                        .providerId(providerId)
                        .level("PROVINCE")
                        .locationCode("79")
                        .active(true)
                        .build()));
        when(qualificationEligibilityService.isEligibleAt(providerId, "AC_CLEANING_MAINTENANCE", NOW))
                .thenReturn(true);
        when(technicianRepository.findByProviderIdAndStatus(providerId, EntityStatus.ACTIVE.name()))
                .thenReturn(List.of(technician));
        when(qualificationEligibilityService.evaluateTechniciansQualifiedForCategory(
                List.of(technician), "AC_CLEANING_MAINTENANCE", NOW))
                .thenReturn(Map.of(techId, true));
    }

    private static OffsetDateTime vn(LocalDate d, int hour, int minute) {
        return d.atTime(hour, minute).atZone(VN).toOffsetDateTime();
    }

    private ScheduleWindow availableWindow(LocalDate d, int startH, int startM, int endH, int endM) {
        return ScheduleWindow.builder()
                .id(UUID.randomUUID())
                .technicianId(techId)
                .startsAt(vn(d, startH, startM).toInstant())
                .endsAt(vn(d, endH, endM).toInstant())
                .status("AVAILABLE")
                .build();
    }

    private ScheduleWindow bookedWindow(LocalDate d, int startH, int startM, int endH, int endM) {
        return ScheduleWindow.builder()
                .id(UUID.randomUUID())
                .technicianId(techId)
                .startsAt(vn(d, startH, startM).toInstant())
                .endsAt(vn(d, endH, endM).toInstant())
                .status("BOOKED")
                .allocatedBookingId(UUID.randomUUID())
                .build();
    }

    @Test
    void returnsAvailableWhenAtLeastOneQualifiedTechnicianCoversBufferedWindowWithoutPii() throws Exception {
        when(scheduleWindowRepository.findOverlappingForTechnicians(eq(List.of(techId)), any(), any()))
                .thenReturn(List.of(
                        availableWindow(TOMORROW, 8, 0, 12, 0),
                        availableWindow(TOMORROW, 13, 30, 18, 0)));

        ServiceAvailabilityResponse res = service.getServiceAvailability(
                serviceId, TOMORROW, vn(TOMORROW, 9, 0), null, "79", "26734");

        assertThat(res.coverageMatched()).isTrue();
        assertThat(res.timezone()).isEqualTo("Asia/Ho_Chi_Minh");
        assertThat(res.durationMinutes()).isEqualTo(60);
        assertThat(res.operatingBounds()).isNotNull();
        assertThat(res.operatingBounds().earliestStart()).isEqualTo("08:00");
        assertThat(res.operatingBounds().latestEnd()).isEqualTo("18:00");
        assertThat(res.requestedWindow()).isNotNull();
        assertThat(res.requestedWindow().available()).isTrue();
        assertThat(res.requestedWindow().reason()).isEqualTo(AvailabilityReason.AVAILABLE);
        assertThat(res.requestedWindow().endsAt()).isEqualTo(vn(TOMORROW, 10, 0));
        assertThat(res.suggestedWindows()).isNotEmpty();
        assertThat(res.suggestedWindows().size()).isLessThanOrEqualTo(6);

        // Privacy invariant: response JSON must never expose technicianId, name, or headcount.
        String json = new ObjectMapper().writeValueAsString(res);
        assertThat(json).doesNotContain(techId.toString());
        assertThat(json).doesNotContain("Nguyễn Văn Thợ");
        assertThat(json).doesNotContain("technicianId");
        assertThat(json).doesNotContain("technicianCount");
    }

    @Test
    void returnsOutsideOperatingHoursForTwoAmWithRealOperatingBoundsAndSuggestedWindows() {
        when(scheduleWindowRepository.findOverlappingForTechnicians(eq(List.of(techId)), any(), any()))
                .thenReturn(List.of(
                        availableWindow(TOMORROW, 8, 0, 12, 0),
                        availableWindow(TOMORROW, 13, 30, 17, 30)));

        ServiceAvailabilityResponse res = service.getServiceAvailability(
                serviceId, TOMORROW, vn(TOMORROW, 2, 0), vn(TOMORROW, 3, 0), "79", null);

        assertThat(res.coverageMatched()).isTrue();
        assertThat(res.operatingBounds().earliestStart()).isEqualTo("08:00");
        assertThat(res.operatingBounds().latestEnd()).isEqualTo("17:30");
        assertThat(res.requestedWindow().available()).isFalse();
        assertThat(res.requestedWindow().reason()).isEqualTo(AvailabilityReason.OUTSIDE_OPERATING_HOURS);
        assertThat(res.suggestedWindows()).hasSize(2);
        assertThat(res.suggestedWindows().getFirst().startsAt()).isEqualTo(vn(TOMORROW, 8, 30));
    }

    @Test
    void returnsNoAvailableTechnicianWhenAllTechniciansAreBookedAndSuggestsNextAvailableDay() {
        LocalDate dayAfter = TOMORROW.plusDays(1);
        when(scheduleWindowRepository.findOverlappingForTechnicians(eq(List.of(techId)), any(), any()))
                .thenReturn(List.of(
                        bookedWindow(TOMORROW, 8, 0, 18, 0),
                        availableWindow(dayAfter, 8, 0, 12, 0)));
        when(allocationRepository.findActiveByProviderOverlapping(eq(providerId), any(), any()))
                .thenReturn(List.of(TechnicianAllocation.builder()
                        .id(UUID.randomUUID())
                        .bookingId(UUID.randomUUID())
                        .technicianId(techId)
                        .providerId(providerId)
                        .startsAt(vn(TOMORROW, 8, 0).toInstant())
                        .endsAt(vn(TOMORROW, 18, 0).toInstant())
                        .effectiveStartsAt(vn(TOMORROW, 7, 35).toInstant())
                        .effectiveEndsAt(vn(TOMORROW, 18, 5).toInstant())
                        .status("ALLOCATED")
                        .build()));

        ServiceAvailabilityResponse res = service.getServiceAvailability(
                serviceId, TOMORROW, vn(TOMORROW, 9, 0), vn(TOMORROW, 10, 0), "79", null);

        assertThat(res.coverageMatched()).isTrue();
        assertThat(res.operatingBounds().earliestStart()).isEqualTo("08:00");
        assertThat(res.operatingBounds().latestEnd()).isEqualTo("18:00");
        assertThat(res.requestedWindow().available()).isFalse();
        assertThat(res.requestedWindow().reason()).isEqualTo(AvailabilityReason.NO_AVAILABLE_TECHNICIAN);
        // Nearest-day lookahead finds dayAfter's free window.
        assertThat(res.suggestedWindows()).hasSize(1);
        assertThat(res.suggestedWindows().getFirst().startsAt().toLocalDate()).isEqualTo(dayAfter);
    }

    @Test
    void returnsOutOfCoverageWhenAreaDoesNotMatchOfferingCoverage() {
        ServiceAvailabilityResponse res = service.getServiceAvailability(
                serviceId, TOMORROW, vn(TOMORROW, 9, 0), null, "01", "00001");

        assertThat(res.coverageMatched()).isFalse();
        assertThat(res.operatingBounds()).isNull();
        assertThat(res.requestedWindow().available()).isFalse();
        assertThat(res.requestedWindow().reason()).isEqualTo(AvailabilityReason.OUT_OF_COVERAGE);
        assertThat(res.suggestedWindows()).isEmpty();
    }

    @Test
    void returnsProviderIneligibleWhenQualificationFails() {
        when(qualificationEligibilityService.isEligibleAt(providerId, "AC_CLEANING_MAINTENANCE", NOW))
                .thenReturn(false);

        ServiceAvailabilityResponse res = service.getServiceAvailability(
                serviceId, TOMORROW, vn(TOMORROW, 9, 0), null, "79", null);

        assertThat(res.coverageMatched()).isTrue();
        assertThat(res.requestedWindow().available()).isFalse();
        assertThat(res.requestedWindow().reason()).isEqualTo(AvailabilityReason.PROVIDER_INELIGIBLE);
        assertThat(res.suggestedWindows()).isEmpty();
    }

    @Test
    void rejectsInvalidHorizonPastDateAndReversedIntervalWithValidationError() {
        LocalDate tooFar = LocalDate.of(2027, 1, 2).plusDays(31);
        assertThatThrownBy(() -> service.getServiceAvailability(serviceId, tooFar, null, null, null, null))
                .isInstanceOf(DomainException.class)
                .extracting(ex -> ((DomainException) ex).errorCode())
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());

        LocalDate yesterday = LocalDate.of(2027, 1, 1);
        assertThatThrownBy(() -> service.getServiceAvailability(serviceId, yesterday, null, null, null, null))
                .isInstanceOf(DomainException.class)
                .extracting(ex -> ((DomainException) ex).errorCode())
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());

        assertThatThrownBy(() -> service.getServiceAvailability(
                serviceId, TOMORROW, vn(TOMORROW, 10, 0), vn(TOMORROW, 10, 0), null, null))
                .isInstanceOf(DomainException.class)
                .extracting(ex -> ((DomainException) ex).errorCode())
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());

        assertThatThrownBy(() -> service.getServiceAvailability(serviceId, null, null, null, null, null))
                .isInstanceOf(DomainException.class)
                .extracting(ex -> ((DomainException) ex).errorCode())
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());
    }

    @Test
    void throwsServiceNotFoundWhenOfferingIsInactive() {
        offering.setActive(false);
        assertThatThrownBy(() -> service.getServiceAvailability(serviceId, TOMORROW, null, null, null, null))
                .isInstanceOf(DomainException.class)
                .extracting(ex -> ((DomainException) ex).errorCode())
                .isEqualTo(ProviderErrorCode.SERVICE_NOT_FOUND.name());
    }

    @Test
    void throwsServiceNotFoundWhenOfferingIsSoftDeletedAndRejectsPastSameDayTime() {
        offering.setDeletedAt(NOW.minusSeconds(3600));
        assertThatThrownBy(() -> service.getServiceAvailability(serviceId, TOMORROW, null, null, null, null))
                .isInstanceOf(DomainException.class)
                .extracting(ex -> ((DomainException) ex).errorCode())
                .isEqualTo(ProviderErrorCode.SERVICE_NOT_FOUND.name());

        offering.setDeletedAt(null);
        LocalDate today = LocalDate.of(2027, 1, 2);
        assertThatThrownBy(() -> service.getServiceAvailability(
                serviceId, today, vn(today, 8, 30), vn(today, 9, 30), "79", null))
                .isInstanceOf(DomainException.class)
                .extracting(ex -> ((DomainException) ex).errorCode())
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());
    }

    @Test
    void returnsProviderIneligibleWhenCategoryIsInactive() {
        when(categoryRepository.findByCodeIgnoreCase("AC_CLEANING_MAINTENANCE"))
                .thenReturn(Optional.of(ServiceCategoryEntity.builder()
                        .id(UUID.randomUUID())
                        .code("AC_CLEANING_MAINTENANCE")
                        .name("Suspended")
                        .active(false)
                        .build()));

        ServiceAvailabilityResponse res = service.getServiceAvailability(
                serviceId, TOMORROW, vn(TOMORROW, 9, 0), null, "79", null);

        assertThat(res.requestedWindow().available()).isFalse();
        assertThat(res.requestedWindow().reason()).isEqualTo(AvailabilityReason.PROVIDER_INELIGIBLE);
        assertThat(res.suggestedWindows()).isEmpty();
    }

    @Test
    void doesNotSynthesizePhantomMergedSlotAcrossStaggeredMultiTechnicians() {
        UUID techBId = UUID.randomUUID();
        Technician techB = Technician.builder()
                .id(techBId)
                .providerId(providerId)
                .profileId("tech-profile-2")
                .fullName("Trần Văn B")
                .specialties("AC_CLEANING_MAINTENANCE")
                .status(EntityStatus.ACTIVE.name())
                .isOnline(true)
                .build();
        when(technicianRepository.findByProviderIdAndStatus(providerId, EntityStatus.ACTIVE.name()))
                .thenReturn(List.of(technician, techB));
        when(qualificationEligibilityService.evaluateTechniciansQualifiedForCategory(
                List.of(technician, techB), "AC_CLEANING_MAINTENANCE", NOW))
                .thenReturn(Map.of(techId, true, techBId, true));
        // Tech A: 08:00-10:30 (bookable 08:30-10:00); Tech B: 09:30-12:00 (bookable 10:00-11:30)
        // Neither technician covers 09:30-10:30 (buffered 09:05-10:35)
        when(scheduleWindowRepository.findOverlappingForTechnicians(eq(List.of(techId, techBId)), any(), any()))
                .thenReturn(List.of(
                        ScheduleWindow.builder().id(UUID.randomUUID()).technicianId(techId)
                                .startsAt(vn(TOMORROW, 8, 0).toInstant()).endsAt(vn(TOMORROW, 10, 30).toInstant())
                                .status("AVAILABLE").build(),
                        ScheduleWindow.builder().id(UUID.randomUUID()).technicianId(techBId)
                                .startsAt(vn(TOMORROW, 9, 30).toInstant()).endsAt(vn(TOMORROW, 12, 0).toInstant())
                                .status("AVAILABLE").build()));

        ServiceAvailabilityResponse res = service.getServiceAvailability(
                serviceId, TOMORROW, vn(TOMORROW, 9, 30), vn(TOMORROW, 10, 30), "79", null);

        assertThat(res.requestedWindow().available()).isFalse();
        assertThat(res.requestedWindow().reason()).isEqualTo(AvailabilityReason.NO_AVAILABLE_TECHNICIAN);
        assertThat(res.suggestedWindows()).hasSize(2);
        assertThat(res.suggestedWindows().get(0).startsAt()).isEqualTo(vn(TOMORROW, 8, 30));
        assertThat(res.suggestedWindows().get(0).endsAt()).isEqualTo(vn(TOMORROW, 10, 0));
        assertThat(res.suggestedWindows().get(1).startsAt()).isEqualTo(vn(TOMORROW, 10, 0));
        assertThat(res.suggestedWindows().get(1).endsAt()).isEqualTo(vn(TOMORROW, 11, 30));
        // Within horizon (tomorrow + 3d <= 30d), weekly rules & exceptions must NOT be queried.
        verifyNoInteractions(weeklyRuleRepository);
        verifyNoInteractions(exceptionRepository);
    }

    @Test
    void offlineTechnicianSuggestedSlotStaysStrictlyPastImmediateThreshold() {
        LocalDate today = LocalDate.of(2027, 1, 2);
        technician.setOnline(false);
        when(scheduleWindowRepository.findOverlappingForTechnicians(eq(List.of(techId)), any(), any()))
                .thenReturn(List.of(availableWindow(today, 8, 0, 17, 0)));

        // NOW = 09:00, immediate threshold = 120m -> 11:00 is immediate and rejected for offline tech
        ServiceAvailabilityResponse atBoundary = service.getServiceAvailability(
                serviceId, today, vn(today, 11, 0), vn(today, 12, 0), "79", null);
        assertThat(atBoundary.requestedWindow().available()).isFalse();
        assertThat(atBoundary.requestedWindow().reason()).isEqualTo(AvailabilityReason.NO_AVAILABLE_TECHNICIAN);
        // Suggested window must start strictly after 11:00 (snapped to 11:30), NOT 11:00
        assertThat(atBoundary.suggestedWindows()).hasSize(1);
        assertThat(atBoundary.suggestedWindows().getFirst().startsAt()).isEqualTo(vn(today, 11, 30));

        ServiceAvailabilityResponse atSuggested = service.getServiceAvailability(
                serviceId, today, atBoundary.suggestedWindows().getFirst().startsAt(), null, "79", null);
        assertThat(atSuggested.requestedWindow().available()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void webDateOnlyAndAiStartsAtQueriesShareOneDayCacheKeyAndEvaluateInMemory() {
        Map<String, String> store = new HashMap<>();
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0, String.class)));
        doAnswer(inv -> {
            Duration ttl = inv.getArgument(2, Duration.class);
            assertThat(ttl.toMillis()).isBetween(18_000L, 22_000L);
            store.put(inv.getArgument(0, String.class), inv.getArgument(1, String.class));
            return null;
        }).when(ops).set(anyString(), anyString(), any(Duration.class));

        var metrics = new SimpleMeterRegistry();
        service.setAvailabilityCache(
                new ServiceAvailabilityCache(redis, new ObjectMapper(), metrics, Duration.ofSeconds(20)));

        // Morning 08:00-12:00 AVAILABLE; afternoon 13:00-17:00 BOOKED
        when(scheduleWindowRepository.findOverlappingForTechnicians(eq(List.of(techId)), any(), any()))
                .thenReturn(List.of(
                        availableWindow(TOMORROW, 8, 0, 12, 0),
                        ScheduleWindow.builder()
                                .id(UUID.randomUUID())
                                .technicianId(techId)
                                .startsAt(vn(TOMORROW, 13, 0).toInstant())
                                .endsAt(vn(TOMORROW, 17, 0).toInstant())
                                .status("BOOKED")
                                .build()));

        // 1. Web date-only query -> cache miss (1 DB load)
        ServiceAvailabilityResponse webRes = service.getServiceAvailability(
                serviceId, TOMORROW, null, null, "79", null);
        assertThat(webRes.requestedWindow()).isNull();
        assertThat(webRes.operatingBounds().earliestStart()).isEqualTo("08:00");
        assertThat(webRes.operatingBounds().latestEnd()).isEqualTo("17:00");
        assertThat(webRes.suggestedWindows()).hasSize(1);

        // 2. AI 09:00 query -> Redis HIT, evaluated in RAM -> AVAILABLE
        ServiceAvailabilityResponse ai9am = service.getServiceAvailability(
                serviceId, TOMORROW, vn(TOMORROW, 9, 0), null, "79", null);
        assertThat(ai9am.requestedWindow().available()).isTrue();
        assertThat(ai9am.requestedWindow().reason()).isEqualTo(AvailabilityReason.AVAILABLE);

        // 3. AI 02:00 query -> same Redis HIT, evaluated in RAM -> OUTSIDE_OPERATING_HOURS
        ServiceAvailabilityResponse ai2am = service.getServiceAvailability(
                serviceId, TOMORROW, vn(TOMORROW, 2, 0), null, "79", null);
        assertThat(ai2am.requestedWindow().available()).isFalse();
        assertThat(ai2am.requestedWindow().reason()).isEqualTo(AvailabilityReason.OUTSIDE_OPERATING_HOURS);

        // 4. AI 14:00 (booked) query -> same Redis HIT, evaluated in RAM -> NO_AVAILABLE_TECHNICIAN
        ServiceAvailabilityResponse ai2pm = service.getServiceAvailability(
                serviceId, TOMORROW, vn(TOMORROW, 14, 0), null, "79", null);
        assertThat(ai2pm.requestedWindow().available()).isFalse();
        assertThat(ai2pm.requestedWindow().reason()).isEqualTo(AvailabilityReason.NO_AVAILABLE_TECHNICIAN);

        // Repository was queried EXACTLY ONCE across all 4 Web + AI requests!
        verify(offeringRepository, times(1)).findById(serviceId);
        assertThat(metrics.get("homecare.availability.cache").tag("outcome", "miss").counter().count())
                .isEqualTo(1.0);
        assertThat(metrics.get("homecare.availability.cache").tag("outcome", "hit").counter().count())
                .isEqualTo(3.0);

        // 5. Redis timeout on another date -> fail-open to DB, never fails request
        LocalDate nextDay = TOMORROW.plusDays(1);
        when(ops.get(anyString())).thenThrow(new IllegalStateException("Redis timeout"));
        when(scheduleWindowRepository.findOverlappingForTechnicians(eq(List.of(techId)), any(), any()))
                .thenReturn(List.of(availableWindow(nextDay, 8, 0, 12, 0)));

        ServiceAvailabilityResponse failOpen = service.getServiceAvailability(
                serviceId, nextDay, vn(nextDay, 9, 0), null, "79", null);
        assertThat(failOpen.requestedWindow().available()).isTrue();
        verify(offeringRepository, times(2)).findById(serviceId);
    }
}
