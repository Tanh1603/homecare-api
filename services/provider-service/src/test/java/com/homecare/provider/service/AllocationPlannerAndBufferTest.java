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
import com.homecare.provider.repository.ProviderAllocationOperationRepository;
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
    @Autowired
    ProviderAllocationOperationRepository operations;
    @Autowired
    ProviderScheduleProperties scheduleProperties;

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
                .assignmentStatus("PLANNED")
                .generation(1L)
                .createdAt(Instant.now())
                .build();

        Map<UUID, List<ScheduleWindow>> wMap = Map.of(
                ktvA.getId(), List.of(availableWindow(ktvA, effStart, reqStart), ktvABooked,
                        availableWindow(ktvA, reqEnd, effEnd)),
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
        elecAlloc.setAssignmentStatus("PLANNED");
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
                wMap.put(tech.getId(), List.of(
                        availableWindow(tech, effStart, reqStart),
                        ScheduleWindow.builder().id(UUID.randomUUID()).technicianId(tech.getId())
                                .startsAt(reqStart).endsAt(reqEnd).status("BOOKED")
                                .allocatedBookingId(bId).createdAt(Instant.now()).build(),
                        availableWindow(tech, reqEnd, effEnd)));
                aMap.put(tech.getId(), List.of(TechnicianAllocation.builder()
                        .id(UUID.randomUUID()).intentId("bench-i-" + i).bookingId(bId)
                        .technicianId(tech.getId()).providerId(providerId)
                        .serviceCategory("ELECTRICAL").startsAt(reqStart).endsAt(reqEnd)
                        .effectiveStartsAt(effStart).effectiveEndsAt(effEnd)
                        .status("ALLOCATED").assignmentStatus("PLANNED").generation(1L)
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
        Instant firstStart = shiftStart.plus(25, MINUTES);
        Instant firstEnd = firstStart.plus(60, MINUTES);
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
                firstStart, firstEnd, provider.getId(), true, null,
                "Q7", Set.of(), now.plus(1, DAYS), false, 0L);
        assertThat(areaMiss.allocated()).isFalse();

        // 2. First feasible start is 08:25 so the 25m prep and travel fit inside the shift.
        UUID bEarly = UUID.randomUUID();
        var beforeShift = service.allocateTechnicianForBooking(
                UUID.randomUUID(), "op-early-" + bEarly, bEarly, offering.getId(), catCode,
                shiftStart, shiftStart.plus(60, MINUTES), provider.getId(), true, null,
                "Q1", Set.of(), now.plus(1, DAYS), false, 0L);
        assertThat(beforeShift.allocated()).isFalse();

        UUID bFirst = UUID.randomUUID();
        var first = service.allocateTechnicianForBooking(
                UUID.randomUUID(), "op-first-" + bFirst, bFirst, offering.getId(), catCode,
                firstStart, firstEnd, provider.getId(), true, null,
                "Q1", Set.of(), now.plus(1, DAYS), false, 0L);
        assertThat(first.allocated()).isTrue();
        assertThat(first.assignmentStatus()).isEqualTo("PLANNED");
        assertThat(first.offerExpiresAt()).isNull();
        assertThat(service.commitBookingAllocation(bFirst, techQ1.getId(), first.assignmentGeneration())
                .allocated()).isFalse();
        var firstOffered = service.promotePlannedAllocation(bFirst, first.assignmentGeneration(), now.plus(1, DAYS));
        assertThat(firstOffered.allocated()).isTrue();
        assertThat(firstOffered.assignmentStatus()).isEqualTo("OFFERED");

        // 3. A back-to-back booking collides with the first booking's effective interval.
        UUID bTight = UUID.randomUUID();
        var tight = service.allocateTechnicianForBooking(
                UUID.randomUUID(), "op-tight-" + bTight, bTight, offering.getId(), catCode,
                firstEnd, firstEnd.plus(60, MINUTES), provider.getId(), true, null,
                "Q1", Set.of(), now.plus(1, DAYS), false, 0L);
        assertThat(tight.allocated()).isFalse();

        // 4. Spanning across 12:00-13:00 BREAK (11:30 - 13:30) -> INFEASIBLE
        UUID bBreak = UUID.randomUUID();
        var onBreak = service.allocateTechnicianForBooking(
                UUID.randomUUID(), "op-brk-" + bBreak, bBreak, offering.getId(), catCode,
                shiftStart.plus(210, MINUTES), shiftStart.plus(330, MINUTES), provider.getId(), true, null,
                "Q1", Set.of(), now.plus(1, DAYS), false, 0L);
        assertThat(onBreak.allocated()).isFalse();

        UUID bCleanup = UUID.randomUUID();
        var cleanupDuringBreak = service.allocateTechnicianForBooking(
                UUID.randomUUID(), "op-cleanup-" + bCleanup, bCleanup, offering.getId(), catCode,
                shiftStart.plus(180, MINUTES), shiftStart.plus(240, MINUTES), provider.getId(), true, null,
                "Q1", Set.of(), now.plus(1, DAYS), false, 0L);
        assertThat(cleanupDuringBreak.allocated()).isFalse();

        // 5. After the offer is committed, an unsuccessful reassignment preserves the allocation.
        var staleCommit = service.commitBookingAllocation(bFirst, techQ1.getId(), first.assignmentGeneration() + 1);
        assertThat(staleCommit.allocated()).isFalse();
        assertThat(staleCommit.failureReason()).isEqualTo("STALE_ASSIGNMENT_GENERATION");

        var committed = service.commitBookingAllocation(bFirst, techQ1.getId(), first.assignmentGeneration());
        assertThat(committed.allocated()).isTrue();
        assertThat(committed.assignmentStatus()).isEqualTo("COMMITTED");

        var reassignNone = service.reassignBookingAuto(
                bFirst, offering.getId(), catCode, firstStart, firstEnd,
                provider.getId(), "Q1", Set.of(techQ1.getId()), "Declined", now.plus(1, DAYS));
        assertThat(reassignNone.allocated()).isFalse();
        assertThat(allocations.findByBookingIdAndStatus(bFirst, "ALLOCATED"))
                .get().satisfies(retained -> {
                    assertThat(retained.getId()).isEqualTo(committed.allocationId());
                    assertThat(retained.getTechnicianId()).isEqualTo(techQ1.getId());
                    assertThat(retained.getAssignmentStatus()).isEqualTo("COMMITTED");
                    assertThat(retained.getGeneration()).isEqualTo(committed.assignmentGeneration());
                });

        UUID bExpired = UUID.randomUUID();
        Instant expiredOfferStart = shiftStart.plus(360, MINUTES);
        var expired = service.allocateTechnicianForBooking(
                UUID.randomUUID(), "op-expired-" + bExpired, bExpired, offering.getId(), catCode,
                expiredOfferStart, expiredOfferStart.plus(60, MINUTES), provider.getId(), true, null,
                "Q1", Set.of(), now.minus(1, MINUTES), false, 0L);
        assertThat(expired.allocated()).isTrue();
        assertThat(expired.assignmentStatus()).isEqualTo("PLANNED");
        var expiredPromoted = service.promotePlannedAllocation(bExpired, expired.assignmentGeneration(), now.minus(1, MINUTES));
        assertThat(expiredPromoted.allocated()).isTrue();
        assertThat(expiredPromoted.assignmentStatus()).isEqualTo("OFFERED");
        var expiredCommit = service.commitBookingAllocation(bExpired, techQ1.getId(), expired.assignmentGeneration());
        assertThat(expiredCommit.allocated()).isFalse();
        assertThat(expiredCommit.failureReason()).isEqualTo("STALE_ASSIGNMENT_GENERATION");
        assertThat(allocations.findByBookingIdAndStatus(bExpired, "ALLOCATED"))
                .get().extracting(TechnicianAllocation::getAssignmentStatus).isEqualTo("OFFERED");

        UUID bReassigned = UUID.randomUUID();
        Instant reassignStart = firstEnd.plus(45, MINUTES);
        Instant reassignEnd = reassignStart.plus(60, MINUTES);
        Instant expiresAt = now.plus(1, DAYS);
        var originalOffer = service.allocateTechnicianForBooking(
                UUID.randomUUID(), "op-original-" + bReassigned, bReassigned, offering.getId(), catCode,
                reassignStart, reassignEnd, provider.getId(), true, null, "Q1", Set.of(), expiresAt, false, 0L);
        assertThat(originalOffer.allocated()).isTrue();
        assertThat(originalOffer.technicianId()).isEqualTo(techQ1.getId());

        Technician alternate = technicians.saveAndFlush(Technician.builder()
                .id(UUID.randomUUID()).profileId("alternate-" + orgId).providerId(provider.getId())
                .fullName("KTV thay thế").specialties(catCode).serviceAreaCodes("Q1").experienceYears(3)
                .ratingAvg(5.0).status(EntityStatus.ACTIVE.name()).createdAt(now).build());
        windows.saveAndFlush(availableWindow(alternate, shiftStart, shiftStart.plus(240, MINUTES)));

        long nextGeneration = originalOffer.assignmentGeneration() + 1;
        var newOffer = service.reassignBookingAuto(
                bReassigned, offering.getId(), catCode, reassignStart, reassignEnd,
                provider.getId(), "Q1", Set.of(techQ1.getId()), "Declined", expiresAt, nextGeneration);
        assertThat(newOffer.allocated()).isTrue();
        assertThat(newOffer.technicianId()).isEqualTo(alternate.getId());
        assertThat(newOffer.assignmentGeneration()).isEqualTo(nextGeneration);

        var replay = service.reassignBookingAuto(
                bReassigned, offering.getId(), catCode, reassignStart, reassignEnd,
                provider.getId(), "Q1", Set.of(techQ1.getId()), "Declined", expiresAt, nextGeneration);
        assertThat(replay.allocated()).isTrue();
        assertThat(replay.allocationId()).isEqualTo(newOffer.allocationId());
        assertThat(replay.assignmentGeneration()).isEqualTo(nextGeneration);

        var staleReassign = service.reassignBookingAuto(
                bReassigned, offering.getId(), catCode, reassignStart, reassignEnd,
                provider.getId(), "Q1", Set.of(), "Declined", expiresAt, originalOffer.assignmentGeneration());
        assertThat(staleReassign.allocated()).isFalse();
        assertThat(staleReassign.failureReason()).isEqualTo("STALE_ASSIGNMENT_GENERATION");
        assertThat(allocations.findByBookingIdAndStatus(bReassigned, "ALLOCATED"))
                .get().extracting(TechnicianAllocation::getId).isEqualTo(newOffer.allocationId());
    }

    @Test
    void replanMoveHandlesReversedUuidLockOrderAndReleaseGenerationMarksOperationReleased() {
        Instant shiftStart = vnTime(6, 8, 0);
        Instant now = Instant.now();
        UUID orgId = UUID.randomUUID();
        organizations.saveAndFlush(OrganizationEntity.builder()
                .id(orgId).name("Org Reversed Lock " + orgId).type(OrganizationType.SERVICE)
                .legalEntityType(LegalEntityType.COMPANY).status(OrganizationStatus.APPROVED)
                .phone("0900000124").city("TP. Hồ Chí Minh").ownerUserId("owner-" + orgId)
                .createdAt(now).updatedAt(now).build());
        ProviderEntity provider = providers.saveAndFlush(ProviderEntity.builder()
                .id(orgId).organizationId(orgId).ownerProfileId("owner-" + orgId)
                .name("Provider Reversed Lock " + orgId).city("TP. Hồ Chí Minh").phone("0900000124")
                .status(EntityStatus.ACTIVE.name()).ratingAvg(5.0)
                .bufferPrepMinutes(10).bufferTravelMinutes(15).bufferCleanupMinutes(5).createdAt(now).build());

        String catAc = "AC_REV_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(java.util.Locale.ROOT);
        String catElec = "EL_REV_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(java.util.Locale.ROOT);
        categories.saveAndFlush(ServiceCategoryEntity.builder()
                .id(UUID.randomUUID()).code(catAc).name("Điều hòa").active(true).build());
        categories.saveAndFlush(ServiceCategoryEntity.builder()
                .id(UUID.randomUUID()).code(catElec).name("Điện").active(true).build());

        ServiceOffering acOffering = offerings.saveAndFlush(ServiceOffering.builder()
                .id(UUID.randomUUID()).providerId(provider.getId()).name("Bảo dưỡng AC")
                .category(catAc).active(true).publicationStatus(PublicationStatus.PUBLISHED)
                .estimatedDurationMinutes(60).basePrice(250_000L).createdAt(now).build());
        ServiceOffering elecOffering = offerings.saveAndFlush(ServiceOffering.builder()
                .id(UUID.randomUUID()).providerId(provider.getId()).name("Sửa điện")
                .category(catElec).active(true).publicationStatus(PublicationStatus.PUBLISHED)
                .estimatedDurationMinutes(60).basePrice(200_000L).createdAt(now).build());

        Technician first = technicians.saveAndFlush(Technician.builder()
                .id(UUID.randomUUID()).profileId("t1-" + orgId).providerId(provider.getId())
                .fullName("KTV 1").specialties(catElec).serviceAreaCodes("Q1")
                .experienceYears(5).ratingAvg(5.0).activeAllocations(0).status(EntityStatus.ACTIVE.name()).createdAt(now).build());
        Technician second = technicians.saveAndFlush(Technician.builder()
                .id(UUID.randomUUID()).profileId("t2-" + orgId).providerId(provider.getId())
                .fullName("KTV 2").specialties(catElec).serviceAreaCodes("Q1")
                .experienceYears(3).ratingAvg(5.0).activeAllocations(0).status(EntityStatus.ACTIVE.name()).createdAt(now).build());

        // Ensure oldTech.getId().compareTo(newTech.getId()) > 0 to exercise reversed-UUID lock branch
        Technician oldTech = first.getId().compareTo(second.getId()) > 0 ? first : second;
        Technician newTech = oldTech == first ? second : first;
        assertThat(oldTech.getId().compareTo(newTech.getId())).isGreaterThan(0);
        oldTech.setSpecialties(catAc + "," + catElec);
        oldTech = technicians.saveAndFlush(oldTech);

        Instant slotEnd = shiftStart.plus(240, MINUTES);
        windows.saveAndFlush(availableWindow(oldTech, shiftStart, slotEnd));
        windows.saveAndFlush(availableWindow(newTech, shiftStart, slotEnd));

        Instant bookStart = shiftStart.plus(60, MINUTES);
        Instant bookEnd = bookStart.plus(60, MINUTES);
        UUID plannedBookingId = UUID.randomUUID();
        UUID plannedOpId = UUID.randomUUID();
        var plannedOutcome = service.allocateTechnicianForBooking(
                plannedOpId, "op-" + plannedBookingId, plannedBookingId,
                elecOffering.getId(), catElec, bookStart, bookEnd,
                provider.getId(), true, oldTech.getId(), "Q1", Set.of(), now.plus(1, DAYS), false, 0L);
        assertThat(plannedOutcome.allocated())
                .withFailMessage("plannedOutcome failed: reason=%s outcome=%s",
                        plannedOutcome.failureReason(), plannedOutcome.outcomeStatus())
                .isTrue();
        TechnicianAllocation plannedAlloc = allocations.findByBookingIdAndStatus(plannedBookingId, "ALLOCATED").orElseThrow();
        plannedAlloc.setAssignmentStatus("PLANNED");
        allocations.saveAndFlush(plannedAlloc);

        UUID incomingAcBookingId = UUID.randomUUID();
        UUID incomingOpId = UUID.randomUUID();
        var outcome = service.allocateTechnicianForBooking(
                incomingOpId, "op-" + incomingAcBookingId, incomingAcBookingId,
                acOffering.getId(), catAc, bookStart, bookEnd,
                provider.getId(), true, null, "Q1", Set.of(), now.plus(1, DAYS), false, 0L);

        assertThat(outcome.allocated())
                .withFailMessage("outcome failed: reason=%s outcome=%s",
                        outcome.failureReason(), outcome.outcomeStatus())
                .isTrue();
        assertThat(outcome.technicianId()).isEqualTo(oldTech.getId());
        assertThat(outcome.swappedAllocations()).hasSize(1);
        assertThat(outcome.swappedAllocations().getFirst().bookingId()).isEqualTo(plannedBookingId);
        assertThat(outcome.swappedAllocations().getFirst().technicianId()).isEqualTo(newTech.getId());

        var releaseOutcome = service.releaseBookingThroughGeneration(incomingAcBookingId, outcome.assignmentGeneration());
        assertThat(releaseOutcome.released()).isTrue();
        assertThat(operations.findById(incomingOpId))
                .get().extracting("status").isEqualTo("RELEASED");
    }

    @Test
    void productionPlannedBookingSwapsKtvAForKtvBThenPromotesAndCommits() {
        Instant shiftStart = vnTime(7, 8, 0);
        Instant now = Instant.now();
        UUID orgId = UUID.randomUUID();
        organizations.saveAndFlush(OrganizationEntity.builder()
                .id(orgId).name("Org Planned E2E " + orgId).type(OrganizationType.SERVICE)
                .legalEntityType(LegalEntityType.COMPANY).status(OrganizationStatus.APPROVED)
                .phone("0900000125").city("TP. Hồ Chí Minh").ownerUserId("owner-" + orgId)
                .createdAt(now).updatedAt(now).build());
        ProviderEntity provider = providers.saveAndFlush(ProviderEntity.builder()
                .id(orgId).organizationId(orgId).ownerProfileId("owner-" + orgId)
                .name("Provider Planned E2E").city("TP. Hồ Chí Minh").phone("0900000125")
                .status(EntityStatus.ACTIVE.name()).ratingAvg(5.0)
                .bufferPrepMinutes(10).bufferTravelMinutes(15).bufferCleanupMinutes(5).createdAt(now).build());

        String catAc = "AC_P2_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(java.util.Locale.ROOT);
        String catElec = "EL_P2_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(java.util.Locale.ROOT);
        categories.saveAndFlush(ServiceCategoryEntity.builder()
                .id(UUID.randomUUID()).code(catAc).name("Điều hòa").active(true).build());
        categories.saveAndFlush(ServiceCategoryEntity.builder()
                .id(UUID.randomUUID()).code(catElec).name("Điện").active(true).build());

        ServiceOffering acOffering = offerings.saveAndFlush(ServiceOffering.builder()
                .id(UUID.randomUUID()).providerId(provider.getId()).name("Bảo dưỡng AC")
                .category(catAc).active(true).publicationStatus(PublicationStatus.PUBLISHED)
                .estimatedDurationMinutes(60).basePrice(250_000L).createdAt(now).build());
        ServiceOffering elecOffering = offerings.saveAndFlush(ServiceOffering.builder()
                .id(UUID.randomUUID()).providerId(provider.getId()).name("Sửa điện")
                .category(catElec).active(true).publicationStatus(PublicationStatus.PUBLISHED)
                .estimatedDurationMinutes(60).basePrice(200_000L).createdAt(now).build());

        // Seed only KTV A first so production auto-dispatch puts ELEC booking on KTV A in PLANNED state
        Technician ktvA = technicians.saveAndFlush(Technician.builder()
                .id(UUID.randomUUID()).profileId("ktva-" + orgId).providerId(provider.getId())
                .fullName("KTV A").specialties(catAc + "," + catElec).serviceAreaCodes("Q1")
                .experienceYears(5).ratingAvg(5.0).activeAllocations(0).status(EntityStatus.ACTIVE.name()).createdAt(now).build());
        Instant slotEnd = shiftStart.plus(360, MINUTES);
        windows.saveAndFlush(availableWindow(ktvA, shiftStart, slotEnd));

        Instant bookStart = shiftStart.plus(60, MINUTES);
        Instant bookEnd = bookStart.plus(60, MINUTES);
        UUID elecBookingId = UUID.randomUUID();
        var elecOutcome = service.allocateTechnicianForBooking(
                UUID.randomUUID(), "op-" + elecBookingId, elecBookingId,
                elecOffering.getId(), catElec, bookStart, bookEnd,
                provider.getId(), true, null, "Q1", Set.of(), null, false, 0L);
        assertThat(elecOutcome.allocated()).isTrue();
        assertThat(elecOutcome.technicianId()).isEqualTo(ktvA.getId());
        assertThat(elecOutcome.assignmentStatus()).isEqualTo("PLANNED");
        assertThat(elecOutcome.offerExpiresAt()).isNull();

        // KTV B (Electrical-only) becomes available before AC booking arrives
        Technician ktvB = technicians.saveAndFlush(Technician.builder()
                .id(UUID.randomUUID()).profileId("ktvb-" + orgId).providerId(provider.getId())
                .fullName("KTV B").specialties(catElec).serviceAreaCodes("Q1")
                .experienceYears(3).ratingAvg(5.0).activeAllocations(0).status(EntityStatus.ACTIVE.name()).createdAt(now).build());
        windows.saveAndFlush(availableWindow(ktvB, shiftStart, slotEnd));

        UUID acBookingId = UUID.randomUUID();
        var acOutcome = service.allocateTechnicianForBooking(
                UUID.randomUUID(), "op-" + acBookingId, acBookingId,
                acOffering.getId(), catAc, bookStart, bookEnd,
                provider.getId(), true, null, "Q1", Set.of(), null, false, 0L);
        assertThat(acOutcome.allocated()).isTrue();
        assertThat(acOutcome.technicianId()).isEqualTo(ktvA.getId());
        assertThat(acOutcome.assignmentStatus()).isEqualTo("PLANNED");
        assertThat(acOutcome.swappedAllocations()).hasSize(1);
        assertThat(acOutcome.swappedAllocations().getFirst().bookingId()).isEqualTo(elecBookingId);
        assertThat(acOutcome.swappedAllocations().getFirst().technicianId()).isEqualTo(ktvB.getId());
        assertThat(acOutcome.swappedAllocations().getFirst().assignmentStatus()).isEqualTo("PLANNED");

        // Promote PLANNED -> OFFERED and commit both allocations
        long elecGen = acOutcome.swappedAllocations().getFirst().assignmentGeneration();
        var elecOffered = service.promotePlannedAllocation(elecBookingId, elecGen, now.plus(1, DAYS));
        assertThat(elecOffered.assignmentStatus()).isEqualTo("OFFERED");
        var elecCommitted = service.commitBookingAllocation(elecBookingId, ktvB.getId(), elecGen);
        assertThat(elecCommitted.assignmentStatus()).isEqualTo("COMMITTED");

        var acOffered = service.promotePlannedAllocation(acBookingId, acOutcome.assignmentGeneration(), now.plus(1, DAYS));
        assertThat(acOffered.assignmentStatus()).isEqualTo("OFFERED");
        var acCommitted = service.commitBookingAllocation(acBookingId, ktvA.getId(), acOutcome.assignmentGeneration());
        assertThat(acCommitted.assignmentStatus()).isEqualTo("COMMITTED");

        // Verify controlled legacy rollout toggle issues COMMITTED directly without implicit commit divergence
        scheduleProperties.setRequireExplicitOfferAcceptance(false);
        try {
            UUID legacyBookingId = UUID.randomUUID();
            Instant legacyStart = bookEnd.plus(60, MINUTES);
            var legacyOutcome = service.allocateTechnicianForBooking(
                    UUID.randomUUID(), "op-" + legacyBookingId, legacyBookingId,
                    elecOffering.getId(), catElec, legacyStart, legacyStart.plus(60, MINUTES),
                    provider.getId(), true, null, "Q1", Set.of(), null, false, 0L);
            assertThat(legacyOutcome.allocated()).isTrue();
            assertThat(legacyOutcome.assignmentStatus()).isEqualTo("COMMITTED");
        } finally {
            scheduleProperties.setRequireExplicitOfferAcceptance(true);
        }
    }

    private static ScheduleWindow availableWindow(Technician tech, Instant start, Instant end) {
        return ScheduleWindow.builder().id(UUID.randomUUID()).technicianId(tech.getId())
                .startsAt(start).endsAt(end).status("AVAILABLE").createdAt(Instant.now()).build();
    }
}
