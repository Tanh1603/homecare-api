package com.homecare.provider.service;

import static java.time.temporal.ChronoUnit.DAYS;
import static java.time.temporal.ChronoUnit.MINUTES;
import static org.assertj.core.api.Assertions.assertThat;

import com.homecare.common.domain.EntityStatus;
import com.homecare.provider.config.ProviderScheduleProperties;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ScheduleWindow;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.entity.TechnicianAllocation;
import com.homecare.provider.organization.entity.LegalEntityType;
import com.homecare.provider.organization.entity.OrganizationEntity;
import com.homecare.provider.organization.entity.OrganizationStatus;
import com.homecare.provider.organization.entity.OrganizationType;
import com.homecare.provider.organization.repository.OrganizationRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ScheduleWindowRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.repository.TechnicianAllocationRepository;
import com.homecare.provider.repository.TechnicianRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:allocation_planner_buffer_test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
class AllocationPlannerAndBufferTest {

    @Autowired
    ProviderDomainService service;
    @Autowired
    ProviderRepository providers;
    @Autowired
    OrganizationRepository organizations;
    @Autowired
    ServiceCategoryRepository categories;
    @Autowired
    ServiceOfferingRepository offerings;
    @Autowired
    TechnicianRepository technicians;
    @Autowired
    ScheduleWindowRepository windows;
    @Autowired
    TechnicianAllocationRepository allocations;

    private static Instant vnTime(int daysAhead, int hour, int minute) {
        LocalDate d = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")).plusDays(daysAhead);
        return ZonedDateTime.of(d.getYear(), d.getMonthValue(), d.getDayOfMonth(), hour, minute, 0, 0,
                ZoneId.of("Asia/Ho_Chi_Minh")).toInstant();
    }

    @Test
    void augmentingPathReplanMatchesMultiSkillScenarioAndRespectsCommittedOrFrozen() {
        Instant reqStart = vnTime(5, 9, 0);
        Instant reqEnd = reqStart.plus(60, MINUTES);
        var buffer = new AllocationPlanner.BufferPolicy(10, 15, 5);
        Instant effStart = buffer.effectiveStart(reqStart);
        Instant effEnd = buffer.effectiveEnd(reqEnd);
        Instant freeze = Instant.now().plus(120, MINUTES);

        Technician ktvA = Technician.builder()
                .id(UUID.randomUUID())
                .profileId("tech-a")
                .providerId(UUID.randomUUID())
                .fullName("KTV A")
                .specialties("ELECTRICAL,AC")
                .activeAllocations(1)
                .status(EntityStatus.ACTIVE.name())
                .createdAt(Instant.now())
                .build();
        Technician ktvB = Technician.builder()
                .id(UUID.randomUUID())
                .profileId("tech-b")
                .providerId(ktvA.getProviderId())
                .fullName("KTV B")
                .specialties("ELECTRICAL")
                .activeAllocations(0)
                .status(EntityStatus.ACTIVE.name())
                .createdAt(Instant.now())
                .build();

        UUID elecBookingId = UUID.randomUUID();
        ScheduleWindow ktvABooked = ScheduleWindow.builder()
                .id(UUID.randomUUID())
                .technicianId(ktvA.getId())
                .startsAt(reqStart)
                .endsAt(reqEnd)
                .status("BOOKED")
                .allocatedBookingId(elecBookingId)
                .createdAt(Instant.now())
                .build();
        ScheduleWindow ktvBFree = ScheduleWindow.builder()
                .id(UUID.randomUUID())
                .technicianId(ktvB.getId())
                .startsAt(reqStart.minus(60, MINUTES))
                .endsAt(reqEnd.plus(120, MINUTES))
                .status("AVAILABLE")
                .createdAt(Instant.now())
                .build();
        TechnicianAllocation elecAlloc = TechnicianAllocation.builder()
                .id(UUID.randomUUID())
                .intentId("intent-elec")
                .bookingId(elecBookingId)
                .technicianId(ktvA.getId())
                .providerId(ktvA.getProviderId())
                .serviceCategory("ELECTRICAL")
                .startsAt(reqStart)
                .endsAt(reqEnd)
                .effectiveStartsAt(effStart)
                .effectiveEndsAt(effEnd)
                .status("ALLOCATED")
                .assignmentStatus("OFFERED")
                .generation(1L)
                .createdAt(Instant.now())
                .build();

        Map<UUID, List<ScheduleWindow>> wMap = Map.of(
                ktvA.getId(), List.of(ktvABooked),
                ktvB.getId(), List.of(ktvBFree));
        Map<UUID, List<TechnicianAllocation>> aMap = Map.of(
                ktvA.getId(), List.of(elecAlloc),
                ktvB.getId(), List.of());

        AllocationPlanner.SolverResult feasible = AllocationPlanner.planWithBoundedReplan(
                reqStart, reqEnd, effStart, effEnd,
                List.of(ktvA), List.of(ktvA, ktvB), wMap, aMap,
                (alloc, alt) -> SpecialtyMatcher.matchesCategory(alt.getSpecialties(), alloc.getServiceCategory()),
                freeze,
                System.nanoTime() + 1_000_000_000L);
        assertThat(feasible.status()).isEqualTo(AllocationPlanner.SolverStatus.FEASIBLE);
        assertThat(feasible.chosenTechnician().getId()).isEqualTo(ktvA.getId());
        assertThat(feasible.replannedMoves()).hasSize(1);
        assertThat(feasible.replannedMoves().get(0).movedAllocation().getBookingId()).isEqualTo(elecBookingId);
        assertThat(feasible.replannedMoves().get(0).targetTechnician().getId()).isEqualTo(ktvB.getId());

        // Once COMMITTED, the existing allocation must never be moved automatically.
        elecAlloc.setAssignmentStatus("COMMITTED");
        AllocationPlanner.SolverResult lockedOut = AllocationPlanner.planWithBoundedReplan(
                reqStart, reqEnd, effStart, effEnd,
                List.of(ktvA), List.of(ktvA, ktvB), wMap, aMap,
                (alloc, alt) -> SpecialtyMatcher.matchesCategory(alt.getSpecialties(), alloc.getServiceCategory()),
                freeze,
                System.nanoTime() + 1_000_000_000L);
        assertThat(lockedOut.status()).isEqualTo(AllocationPlanner.SolverStatus.INFEASIBLE);

        // Expired deadline returns UNKNOWN instead of misreporting INFEASIBLE.
        elecAlloc.setAssignmentStatus("OFFERED");
        AllocationPlanner.SolverResult timedOut = AllocationPlanner.planWithBoundedReplan(
                reqStart, reqEnd, effStart, effEnd,
                List.of(ktvA), List.of(ktvA, ktvB), wMap, aMap,
                (alloc, alt) -> true,
                freeze,
                System.nanoTime() - 1L);
        assertThat(timedOut.status()).isEqualTo(AllocationPlanner.SolverStatus.UNKNOWN);
    }

    @Test
    void benchmarkFortyBookingsBipartiteSolverUnder250Ms() {
        Instant reqStart = vnTime(10, 9, 0);
        Instant reqEnd = reqStart.plus(60, MINUTES);
        var buffer = AllocationPlanner.resolveBuffer(null, new ProviderScheduleProperties());
        Instant effStart = buffer.effectiveStart(reqStart);
        Instant effEnd = buffer.effectiveEnd(reqEnd);
        Instant freeze = Instant.now().plus(120, MINUTES);

        UUID providerId = UUID.randomUUID();
        List<Technician> allTechs = new ArrayList<>();
        Map<UUID, List<ScheduleWindow>> wMap = new HashMap<>();
        Map<UUID, List<TechnicianAllocation>> aMap = new HashMap<>();
        for (int i = 0; i < 40; i++) {
            Technician tech = Technician.builder()
                    .id(UUID.randomUUID())
                    .profileId("bench-" + i)
                    .providerId(providerId)
                    .fullName("Bench Tech " + i)
                    .specialties(i == 0 ? "AC,ELECTRICAL" : "ELECTRICAL")
                    .activeAllocations(i < 39 ? 1 : 0)
                    .status(EntityStatus.ACTIVE.name())
                    .createdAt(Instant.now())
                    .build();
            allTechs.add(tech);
            if (i < 39) {
                UUID bId = UUID.randomUUID();
                wMap.put(tech.getId(), List.of(ScheduleWindow.builder()
                        .id(UUID.randomUUID()).technicianId(tech.getId())
                        .startsAt(reqStart).endsAt(reqEnd).status("BOOKED")
                        .allocatedBookingId(bId).createdAt(Instant.now()).build()));
                aMap.put(tech.getId(), List.of(TechnicianAllocation.builder()
                        .id(UUID.randomUUID()).intentId("bench-i-" + i).bookingId(bId)
                        .technicianId(tech.getId()).providerId(providerId)
                        .serviceCategory("ELECTRICAL").startsAt(reqStart).endsAt(reqEnd)
                        .effectiveStartsAt(effStart).effectiveEndsAt(effEnd)
                        .status("ALLOCATED").assignmentStatus("OFFERED").generation(1L)
                        .createdAt(Instant.now()).build()));
            } else {
                wMap.put(tech.getId(), List.of(ScheduleWindow.builder()
                        .id(UUID.randomUUID()).technicianId(tech.getId())
                        .startsAt(reqStart.minus(30, MINUTES)).endsAt(reqEnd.plus(60, MINUTES))
                        .status("AVAILABLE").createdAt(Instant.now()).build()));
                aMap.put(tech.getId(), List.of());
            }
        }

        long t0 = System.nanoTime();
        AllocationPlanner.SolverResult res = AllocationPlanner.planWithBoundedReplan(
                reqStart, reqEnd, effStart, effEnd,
                List.of(allTechs.get(0)), allTechs, wMap, aMap,
                (alloc, alt) -> SpecialtyMatcher.matchesCategory(alt.getSpecialties(), alloc.getServiceCategory()),
                freeze,
                t0 + 250_000_000L);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertThat(res.status()).isEqualTo(AllocationPlanner.SolverStatus.FEASIBLE);
        assertThat(elapsedMs).isLessThan(250L);
    }

    @Test
    void enforcesBufferBreaksAreaFilterAndPersistentReplanAndCommitFlow() {
        Instant now = Instant.now();
        String catCode = "TEST_PLANNER_" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(java.util.Locale.ROOT);
        categories.saveAndFlush(ServiceCategoryEntity.builder()
                .id(UUID.randomUUID())
                .code(catCode)
                .name("Test Category")
                .active(true)
                .build());

        UUID orgId = UUID.randomUUID();
        organizations.saveAndFlush(OrganizationEntity.builder()
                .id(orgId)
                .name("Planner Org")
                .type(OrganizationType.SERVICE)
                .legalEntityType(LegalEntityType.COMPANY)
                .status(OrganizationStatus.APPROVED)
                .phone("0900000123")
                .city("TP. Hồ Chí Minh")
                .ownerUserId("owner-" + orgId)
                .createdAt(now)
                .updatedAt(now)
                .build());
        ProviderEntity provider = providers.saveAndFlush(ProviderEntity.builder()
                .id(orgId)
                .organizationId(orgId)
                .ownerProfileId("owner-" + orgId)
                .name("Planner Org")
                .city("TP. Hồ Chí Minh")
                .phone("0900000123")
                .bufferPrepMinutes(10)
                .bufferTravelMinutes(15)
                .bufferCleanupMinutes(5)
                .ratingAvg(5.0)
                .status(EntityStatus.ACTIVE.name())
                .createdAt(now)
                .build());
        ServiceOffering offering = offerings.saveAndFlush(ServiceOffering.builder()
                .id(UUID.randomUUID())
                .providerId(provider.getId())
                .name("Vệ sinh TEST")
                .category(catCode)
                .basePrice(150_000L)
                .estimatedDurationMinutes(60)
                .publicationStatus(PublicationStatus.PUBLISHED)
                .active(true)
                .createdAt(now)
                .build());

        Technician techQ1 = technicians.saveAndFlush(Technician.builder()
                .id(UUID.randomUUID())
                .profileId("tech-q1-" + orgId)
                .providerId(provider.getId())
                .fullName("KTV Quận 1")
                .specialties(catCode)
                .serviceAreaCodes("Q1")
                .experienceYears(3)
                .ratingAvg(5.0)
                .activeAllocations(0)
                .status(EntityStatus.ACTIVE.name())
                .createdAt(now)
                .build());

        Instant shiftStart = vnTime(14, 8, 0);
        Instant shiftEnd = vnTime(14, 17, 0);
        windows.saveAndFlush(ScheduleWindow.builder()
                .id(UUID.randomUUID())
                .technicianId(techQ1.getId())
                .startsAt(shiftStart)
                .endsAt(shiftStart.plus(240, MINUTES)) // 08:00 - 12:00
                .status("AVAILABLE")
                .createdAt(now)
                .build());
        windows.saveAndFlush(ScheduleWindow.builder()
                .id(UUID.randomUUID())
                .technicianId(techQ1.getId())
                .startsAt(shiftStart.plus(240, MINUTES))
                .endsAt(shiftStart.plus(300, MINUTES)) // 12:00 - 13:00 BREAK
                .status("BREAK")
                .createdAt(now)
                .build());
        windows.saveAndFlush(ScheduleWindow.builder()
                .id(UUID.randomUUID())
                .technicianId(techQ1.getId())
                .startsAt(shiftStart.plus(300, MINUTES))
                .endsAt(shiftEnd) // 13:00 - 17:00
                .status("AVAILABLE")
                .createdAt(now)
                .build());

        // 1. Booking outside tech service area (Q7 when tech only covers Q1) -> INFEASIBLE
        UUID bAreaMiss = UUID.randomUUID();
        var areaMiss = service.allocateTechnicianForBooking(
                UUID.randomUUID(), "op-miss-" + bAreaMiss, bAreaMiss, offering.getId(), catCode,
                shiftStart, shiftStart.plus(60, MINUTES), provider.getId(), true, null,
                "Q7", Set.of(), now.plus(1, DAYS), false);
        assertThat(areaMiss.allocated()).isFalse();

        // 2. Shift-start 08:00 - 09:00 in Q1 succeeds
        UUID bFirst = UUID.randomUUID();
        var first = service.allocateTechnicianForBooking(
                UUID.randomUUID(), "op-first-" + bFirst, bFirst, offering.getId(), catCode,
                shiftStart, shiftStart.plus(60, MINUTES), provider.getId(), true, null,
                "Q1", Set.of(), now.plus(1, DAYS), false);
        assertThat(first.allocated()).isTrue();
        assertThat(first.assignmentStatus()).isEqualTo("OFFERED");

        // 3. Back-to-back 09:00 - 10:00 collides with 30m buffer gap (5m cleanup + 25m prep+travel) -> INFEASIBLE
        UUID bTight = UUID.randomUUID();
        var tight = service.allocateTechnicianForBooking(
                UUID.randomUUID(), "op-tight-" + bTight, bTight, offering.getId(), catCode,
                shiftStart.plus(60, MINUTES), shiftStart.plus(120, MINUTES), provider.getId(), true, null,
                "Q1", Set.of(), now.plus(1, DAYS), false);
        assertThat(tight.allocated()).isFalse();

        // 4. Spanning across 12:00-13:00 BREAK (11:30 - 13:30) -> INFEASIBLE
        UUID bBreak = UUID.randomUUID();
        var onBreak = service.allocateTechnicianForBooking(
                UUID.randomUUID(), "op-brk-" + bBreak, bBreak, offering.getId(), catCode,
                shiftStart.plus(210, MINUTES), shiftStart.plus(330, MINUTES), provider.getId(), true, null,
                "Q1", Set.of(), now.plus(1, DAYS), false);
        assertThat(onBreak.allocated()).isFalse();

        // 5. Commit first offer -> COMMITTED, and reassign excluding techQ1 returns INFEASIBLE
        var committed = service.commitBookingAllocation(bFirst, techQ1.getId(), first.assignmentGeneration());
        assertThat(committed.allocated()).isTrue();
        assertThat(committed.assignmentStatus()).isEqualTo("COMMITTED");

        var reassignNone = service.reassignBookingAuto(
                bFirst, offering.getId(), catCode, shiftStart, shiftStart.plus(60, MINUTES),
                provider.getId(), "Q1", Set.of(techQ1.getId()), "Declined", now.plus(1, DAYS));
        assertThat(reassignNone.allocated()).isFalse();
        assertThat(allocations.findByBookingIdAndStatus(bFirst, "ALLOCATED")).isEmpty();
    }
}
