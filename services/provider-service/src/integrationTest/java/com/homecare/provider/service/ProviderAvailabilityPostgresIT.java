package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.web.servlet.ServletCorrelationIdFilter;
import com.homecare.provider.dto.ProviderDtos.AvailabilityReason;
import com.homecare.provider.dto.ProviderDtos.ServiceAvailabilityResponse;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ScheduleWindow;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.ServiceCoverageAreaEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.entity.ServicePriceType;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.entity.TechnicianAllocation;
import com.homecare.provider.entity.WeeklyScheduleRule;
import com.homecare.provider.entity.WeeklyScheduleRuleInterval;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ScheduleWindowRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceCoverageAreaRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.repository.TechnicianAllocationRepository;
import com.homecare.provider.repository.TechnicianRepository;
import com.homecare.provider.repository.WeeklyScheduleRuleRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {
        "spring.task.scheduling.enabled=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "homecare.security.enforce-gateway=false"
})
@Testcontainers
class ProviderAvailabilityPostgresIT {

    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Autowired
    WebApplicationContext webApplicationContext;

    @Autowired
    ServletCorrelationIdFilter correlationIdFilter;

    MockMvc mockMvc;

    @BeforeEach
    void setUpMockMvc() {
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .addFilters(correlationIdFilter)
                .build();
    }

    @Autowired
    ProviderAvailabilityService availabilityService;

    @Autowired
    ProviderRepository providerRepository;

    @Autowired
    ServiceCategoryRepository categoryRepository;

    @Autowired
    ServiceOfferingRepository offeringRepository;

    @Autowired
    ServiceCoverageAreaRepository coverageRepository;

    @Autowired
    TechnicianRepository technicianRepository;

    @Autowired
    ScheduleWindowRepository windowRepository;

    @Autowired
    TechnicianAllocationRepository allocationRepository;

    @Autowired
    WeeklyScheduleRuleRepository weeklyRuleRepository;

    private static OffsetDateTime vn(LocalDate d, int hour, int minute) {
        return d.atTime(hour, minute).atZone(VN).toOffsetDateTime();
    }

    @Test
    void endToEndAvailabilityWithRealPostgresScheduleWindowsAndBookedAllocations() throws Exception {
        String catCode = "AVAIL_IT_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        Instant now = Instant.now();
        categoryRepository.saveAndFlush(ServiceCategoryEntity.builder()
                .id(UUID.randomUUID())
                .code(catCode)
                .name("IT Availability Category")
                .active(true)
                .requiresQualification(false)
                .createdAt(now)
                .updatedAt(now)
                .build());

        UUID providerId = UUID.randomUUID();
        providerRepository.saveAndFlush(ProviderEntity.builder()
                .id(providerId)
                .organizationId(providerId)
                .name("Postgres IT Provider")
                .city("TP.HCM")
                .phone("0909000111")
                .status("ACTIVE")
                .createdAt(now)
                .build());

        UUID offeringId = UUID.randomUUID();
        offeringRepository.saveAndFlush(ServiceOffering.builder()
                .id(offeringId)
                .providerId(providerId)
                .name("Vệ sinh chuyên sâu")
                .category(catCode)
                .basePrice(250_000L)
                .priceType(ServicePriceType.FIXED)
                .estimatedDurationMinutes(60)
                .active(true)
                .publicationStatus(PublicationStatus.PUBLISHED)
                .createdAt(now)
                .build());

        coverageRepository.saveAndFlush(ServiceCoverageAreaEntity.builder()
                .id(UUID.randomUUID())
                .serviceOfferingId(offeringId)
                .providerId(providerId)
                .level("PROVINCE")
                .locationCode("79")
                .active(true)
                .createdAt(now)
                .build());

        UUID techId = UUID.randomUUID();
        technicianRepository.saveAndFlush(Technician.builder()
                .id(techId)
                .providerId(providerId)
                .profileId("it-tech-" + techId)
                .fullName("KTV Postgres IT")
                .specialties(catCode)
                .status(EntityStatus.ACTIVE.name())
                .isOnline(true)
                .createdAt(now)
                .build());

        LocalDate targetDate = LocalDate.now(VN).plusDays(2);
        UUID bookedBookingId = UUID.randomUUID();
        // Morning 08:00-12:00 fully BOOKED; afternoon 13:30-17:30 AVAILABLE
        windowRepository.saveAndFlush(ScheduleWindow.builder()
                .id(UUID.randomUUID())
                .technicianId(techId)
                .startsAt(vn(targetDate, 8, 0).toInstant())
                .endsAt(vn(targetDate, 12, 0).toInstant())
                .status("BOOKED")
                .allocatedBookingId(bookedBookingId)
                .createdAt(now)
                .build());
        windowRepository.saveAndFlush(ScheduleWindow.builder()
                .id(UUID.randomUUID())
                .technicianId(techId)
                .startsAt(vn(targetDate, 13, 30).toInstant())
                .endsAt(vn(targetDate, 17, 30).toInstant())
                .status("AVAILABLE")
                .createdAt(now)
                .build());
        allocationRepository.saveAndFlush(TechnicianAllocation.builder()
                .id(UUID.randomUUID())
                .intentId("it-avail-" + bookedBookingId)
                .bookingId(bookedBookingId)
                .technicianId(techId)
                .providerId(providerId)
                .serviceId(offeringId)
                .serviceCategory(catCode)
                .startsAt(vn(targetDate, 8, 0).toInstant())
                .endsAt(vn(targetDate, 12, 0).toInstant())
                .effectiveStartsAt(vn(targetDate, 7, 35).toInstant())
                .effectiveEndsAt(vn(targetDate, 12, 5).toInstant())
                .status("ALLOCATED")
                .assignmentStatus("COMMITTED")
                .generation(1L)
                .createdAt(now)
                .updatedAt(now)
                .build());

        // 1. Afternoon 14:30-15:30 -> AVAILABLE
        ServiceAvailabilityResponse afternoon = availabilityService.getServiceAvailability(
                offeringId, targetDate, vn(targetDate, 14, 30), vn(targetDate, 15, 30), "79", null);
        assertThat(afternoon.requestedWindow().available()).isTrue();
        assertThat(afternoon.requestedWindow().reason()).isEqualTo(AvailabilityReason.AVAILABLE);
        assertThat(afternoon.operatingBounds().earliestStart()).isEqualTo("08:00");
        assertThat(afternoon.operatingBounds().latestEnd()).isEqualTo("17:30");

        // 2. Morning 09:00-10:00 (booked) -> NO_AVAILABLE_TECHNICIAN, suggests afternoon
        mockMvc.perform(get("/api/v1/services/{serviceId}/availability", offeringId)
                        .param("date", targetDate.toString())
                        .param("startsAt", vn(targetDate, 9, 0).toString())
                        .param("endsAt", vn(targetDate, 10, 0).toString())
                        .param("provinceCode", "79"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.coverageMatched").value(true))
                .andExpect(jsonPath("$.data.requestedWindow.available").value(false))
                .andExpect(jsonPath("$.data.requestedWindow.reason").value("NO_AVAILABLE_TECHNICIAN"))
                .andExpect(jsonPath("$.data.suggestedWindows.length()").value(1));

        // 3. 02:00 AM -> OUTSIDE_OPERATING_HOURS
        mockMvc.perform(get("/api/v1/services/{serviceId}/availability", offeringId)
                        .param("date", targetDate.toString())
                        .param("startsAt", vn(targetDate, 2, 0).toString())
                        .param("provinceCode", "79"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.requestedWindow.available").value(false))
                .andExpect(jsonPath("$.data.requestedWindow.reason").value("OUTSIDE_OPERATING_HOURS"));

        // 4. Out of coverage (provinceCode=01) -> OUT_OF_COVERAGE
        mockMvc.perform(get("/api/v1/services/{serviceId}/availability", offeringId)
                        .param("date", targetDate.toString())
                        .param("startsAt", vn(targetDate, 14, 30).toString())
                        .param("provinceCode", "01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.coverageMatched").value(false))
                .andExpect(jsonPath("$.data.requestedWindow.reason").value("OUT_OF_COVERAGE"))
                .andExpect(jsonPath("$.data.suggestedWindows.length()").value(0));

        // 5. Invalid > 30 days horizon -> 400 Bad Request
        mockMvc.perform(get("/api/v1/services/{serviceId}/availability", offeringId)
                        .param("date", LocalDate.now(VN).plusDays(35).toString()))
                .andExpect(status().isBadRequest());

        // 6. Beyond materialized horizon (today + 30) uses WeeklyScheduleRuleRepository @EntityGraph
        LocalDate day30 = LocalDate.now(VN).plusDays(30);
        WeeklyScheduleRule rule = WeeklyScheduleRule.builder()
                .id(UUID.randomUUID())
                .technicianId(techId)
                .timezone("Asia/Ho_Chi_Minh")
                .effectiveFrom(LocalDate.now(VN))
                .createdAt(now)
                .updatedAt(now)
                .intervals(new ArrayList<>())
                .build();
        WeeklyScheduleRuleInterval interval = WeeklyScheduleRuleInterval.builder()
                .id(UUID.randomUUID())
                .rule(rule)
                .dayOfWeek((short) day30.getDayOfWeek().getValue())
                .startTime(LocalTime.of(9, 0))
                .endTime(LocalTime.of(12, 0))
                .build();
        rule.setIntervals(new ArrayList<>(List.of(interval)));
        weeklyRuleRepository.saveAndFlush(rule);

        mockMvc.perform(get("/api/v1/services/{serviceId}/availability", offeringId)
                        .param("date", day30.toString())
                        .param("startsAt", vn(day30, 9, 30).toString())
                        .param("endsAt", vn(day30, 10, 30).toString())
                        .param("provinceCode", "79"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.coverageMatched").value(true))
                .andExpect(jsonPath("$.data.requestedWindow.available").value(true))
                .andExpect(jsonPath("$.data.requestedWindow.reason").value("AVAILABLE"))
                .andExpect(jsonPath("$.data.operatingBounds.earliestStart").value("09:00"))
                .andExpect(jsonPath("$.data.operatingBounds.latestEnd").value("12:00"));
    }
}
