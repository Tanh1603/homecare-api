package com.homecare.provider.service;

import static java.time.temporal.ChronoUnit.DAYS;
import static java.time.temporal.ChronoUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;

import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.provider.dto.ProviderDtos.CreateScheduleWindowRequest;
import com.homecare.provider.entity.ScheduleWindow;
import com.homecare.provider.organization.entity.OrgRole;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ScheduleWindowRepository;
import com.homecare.provider.repository.TechnicianRepository;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:allocation_window_test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
class AllocationWindowTest {
    @Autowired ProviderDomainService service;
    @Autowired ScheduleWindowRepository windows;
    @Autowired ProviderRepository providers;
    @MockitoSpyBean TechnicianRepository technicians;
    @Autowired ApplicationContext context;
    @Test void allocationMarksOnlyTheBookedInterval() {
        Instant start = Instant.now().truncatedTo(SECONDS).plusSeconds(7200);
        UUID booking = UUID.randomUUID();
        var allocated = service.allocateTechnicianForBooking(null, "test-" + booking, booking,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID, "AC", start, start.plusSeconds(1800), null, false, null,
                null, java.util.Set.of(), null, false, 0L);
        assertThat(allocated.allocated()).isTrue();
        assertThat(windows.findByTechnicianIdOrderByStartsAtAsc(allocated.technicianId()))
                .anySatisfy(w -> {
                    assertThat(w.getAllocatedBookingId()).isEqualTo(booking);
                    assertThat(w.getStartsAt()).isEqualTo(start);
                    assertThat(w.getEndsAt()).isEqualTo(start.plusSeconds(1800));
                    assertThat(w.getStatus()).isEqualTo("BOOKED");
                });
        assertThat(windows.findAvailableCovering(allocated.technicianId(), start.plusSeconds(1800), start.plusSeconds(3600))).isNotEmpty();
    }

    @Test void terminalEventReleasesBookingOnlyOnce() {
        Instant start = Instant.now().plusSeconds(10800);
        UUID booking = UUID.randomUUID();
        var allocated = service.allocateTechnicianForBooking(null, "release-" + booking, booking,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID, "AC", start, start.plusSeconds(1800), null, false, null,
                null, java.util.Set.of(), null, false, 0L);
        assertThat(allocated.allocated()).isTrue();
        int load = service.getTechnician(allocated.technicianId()).activeAllocations();
        var consumer = context.getBean(ProviderBookingConsumer.class);
        String event = "{\"eventType\":\"booking.cancelled.v1\",\"data\":{\"bookingId\":\"" + booking + "\"}}";
        consumer.onEvent(event); consumer.onEvent(event);
        assertThat(service.getTechnician(allocated.technicianId()).activeAllocations()).isEqualTo(load - 1);
        assertThat(windows.findByTechnicianIdOrderByStartsAtAsc(allocated.technicianId()))
                .noneMatch(w -> booking.equals(w.getAllocatedBookingId()));
    }

    @Test void completedBookingKeepsItsSlotBookedAndFreesTechnicianLoadOnce() {
        Instant start = Instant.now().plusSeconds(14400);
        UUID booking = UUID.randomUUID();
        var allocated = service.allocateTechnicianForBooking(null, "complete-" + booking, booking,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID, "AC", start, start.plusSeconds(1800), null, false, null,
                null, java.util.Set.of(), null, false, 0L);
        assertThat(allocated.allocated()).isTrue();
        int load = service.getTechnician(allocated.technicianId()).activeAllocations();
        var consumer = context.getBean(ProviderBookingConsumer.class);
        String event = "{\"eventType\":\"booking.completed.v1\",\"data\":{\"bookingId\":\"" + booking + "\"}}";
        consumer.onEvent(event); consumer.onEvent(event);
        assertThat(service.getTechnician(allocated.technicianId()).activeAllocations()).isEqualTo(load - 1);
        assertThat(windows.findByTechnicianIdOrderByStartsAtAsc(allocated.technicianId()))
                .anySatisfy(w -> {
                    assertThat(w.getAllocatedBookingId()).isEqualTo(booking);
                    assertThat(w.getStatus()).isEqualTo("BOOKED");
                });
    }

    @Test void releasedIntervalCanBeBookedTogetherWithItsAdjacentFreeTime() {
        Instant start = Instant.now().truncatedTo(SECONDS).plus(45, DAYS);
        Instant shiftStart = start.minusSeconds(1800);
        Instant shiftEnd = start.plusSeconds(3600);
        service.createScheduleWindow(ProviderDataInitializer.DEMO_TECH_ID.toString(),
                orgAdminActor(ProviderDataInitializer.PROVIDER_1_ID),
                new CreateScheduleWindowRequest(shiftStart, shiftEnd));
        UUID booking = UUID.randomUUID();
        var allocated = service.allocateTechnicianForBooking(null, "merge-" + booking, booking,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID, "AC", start, start.plusSeconds(1800),
                ProviderDataInitializer.PROVIDER_1_ID, true, ProviderDataInitializer.DEMO_TECH_ID,
                null, java.util.Set.of(), null, false, 0L);
        assertThat(allocated.allocated()).isTrue();
        service.releaseBooking(booking);
        assertThat(windows.findAvailableCovering(allocated.technicianId(), shiftStart, shiftEnd)).isNotEmpty();
    }

    @Test void suspendedProviderCannotReceiveManualAllocation() {
        var provider = providers.findById(ProviderDataInitializer.PROVIDER_1_ID).orElseThrow();
        provider.setStatus("INACTIVE"); provider = providers.saveAndFlush(provider);
        try {
            Instant start = Instant.now().plusSeconds(21600);
            UUID booking = UUID.randomUUID();
            var result = service.allocateTechnicianForBooking(null, "suspended-" + booking, booking,
                    ProviderDataInitializer.SERVICE_AC_CLEAN_ID, "AC", start, start.plusSeconds(1800),
                    provider.getId(), true, ProviderDataInitializer.DEMO_TECH_ID,
                null, java.util.Set.of(), null, false, 0L);
            assertThat(result.allocated()).isFalse();
        } finally {
            provider.setStatus("ACTIVE"); providers.saveAndFlush(provider);
        }
    }

    @Test void fallsBackToSecondTechnicianWhenFirstSlotIsTakenAfterFilter() {
        Instant start = Instant.now().plus(20, DAYS);
        Instant end = start.plusSeconds(1800);
        UUID stealingBookingId = UUID.randomUUID();
        var realTech1 = technicians.findById(ProviderDataInitializer.DEMO_TECH_ID).orElseThrow();
        Mockito.doAnswer(inv -> {
            for (var w : windows.findAvailableCovering(ProviderDataInitializer.DEMO_TECH_ID, start, end)) {
                w.setStatus("BOOKED");
                w.setAllocatedBookingId(stealingBookingId);
                windows.saveAndFlush(w);
            }
            return Optional.of(realTech1);
        }).when(technicians).lockByIdNoWait(ProviderDataInitializer.DEMO_TECH_ID);

        try {
            UUID bookingId = UUID.randomUUID();
            var result = service.allocateTechnicianForBooking(null, "cand-race-" + bookingId, bookingId,
                    ProviderDataInitializer.SERVICE_AC_CLEAN_ID, "AC", start, end, null, false, null,
                null, java.util.Set.of(), null, false, 0L);
            assertThat(result.allocated()).isTrue();
            assertThat(result.technicianId()).isNotEqualTo(ProviderDataInitializer.DEMO_TECH_ID);
        } finally {
            Mockito.reset(technicians);
            for (var w : windows.findByTechnicianIdOrderByStartsAtAsc(ProviderDataInitializer.DEMO_TECH_ID)) {
                if (stealingBookingId.equals(w.getAllocatedBookingId())) {
                    w.setStatus("AVAILABLE");
                    w.setAllocatedBookingId(null);
                    windows.saveAndFlush(w);
                }
            }
        }
    }

    @Test void fallsBackToSecondTechnicianWhenFirstIsLockedNoWait() {
        Instant start = Instant.now().plus(25, DAYS);
        Instant end = start.plusSeconds(1800);
        assertThat(windows.findAvailableCovering(ProviderDataInitializer.DEMO_TECH_ID, start, end)).isNotEmpty();

        Mockito.doThrow(new CannotAcquireLockException("locked")).when(technicians)
                .lockByIdNoWait(ProviderDataInitializer.DEMO_TECH_ID);

        try {
            UUID bookingId = UUID.randomUUID();
            var result = service.allocateTechnicianForBooking(null, "cand-nowait-" + bookingId, bookingId,
                    ProviderDataInitializer.SERVICE_AC_CLEAN_ID, "AC", start, end, null, false, null,
                null, java.util.Set.of(), null, false, 0L);
            assertThat(result.allocated()).isTrue();
            assertThat(result.technicianId()).isNotEqualTo(ProviderDataInitializer.DEMO_TECH_ID);
            Mockito.verify(technicians).lockByIdNoWait(ProviderDataInitializer.DEMO_TECH_ID);
        } finally {
            Mockito.reset(technicians);
        }
    }

    @Test void suspendedProviderOfferingCannotAllocateAnotherProviderWithoutStrictMatch() {
        var provider = providers.findById(ProviderDataInitializer.PROVIDER_1_ID).orElseThrow();
        provider.setStatus("INACTIVE");
        provider = providers.saveAndFlush(provider);
        try {
            Instant start = Instant.now().plus(26, DAYS);
            UUID booking = UUID.randomUUID();
            var result = service.allocateTechnicianForBooking(null, "suspended-nostrict-" + booking, booking,
                    ProviderDataInitializer.SERVICE_AC_CLEAN_ID, "AC", start, start.plusSeconds(1800),
                    null, false, null,
                null, java.util.Set.of(), null, false, 0L);
            assertThat(result.allocated()).isFalse();
            assertThat(result.failureReason()).isEqualTo("SERVICE_NOT_AVAILABLE");
        } finally {
            provider.setStatus("ACTIVE");
            providers.saveAndFlush(provider);
        }
    }

    @Test void bookingConsumerIgnoresUnknownEventWithoutBookingId() {
        var consumer = context.getBean(ProviderBookingConsumer.class);
        assertThatCode(() -> consumer.onEvent("{\"eventType\":\"booking.created.v1\",\"data\":{}}"))
                .doesNotThrowAnyException();
        assertThatCode(() -> consumer.onEvent("{\"eventType\":\"booking.completed.v1\",\"data\":{\"bookingId\":\"not-a-uuid\"}}"))
                .doesNotThrowAnyException();
    }

    private ActorContext orgAdminActor(UUID providerId) {
        return new ActorContext(
                "org-admin-test",
                AccessMode.ORGANIZATION,
                providerId,
                Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(),
                Set.of(OrgRole.ORG_ADMIN.name()),
                Set.of(RbacConstants.PERM_SCHEDULE_MANAGE));
    }

    @Test void operationIdEnforcesIdempotencyReleasedTombstoneAndCachedFailure() {
        Instant start = Instant.now().truncatedTo(SECONDS).plus(60, DAYS);
        Instant end = start.plusSeconds(1800);
        service.createScheduleWindow(ProviderDataInitializer.DEMO_TECH_ID.toString(),
                orgAdminActor(ProviderDataInitializer.PROVIDER_1_ID),
                new CreateScheduleWindowRequest(start.minusSeconds(1800), start.plusSeconds(3600)));

        // 1. Release before Allocate creates RELEASED tombstone and blocks late Allocate
        UUID booking1 = UUID.randomUUID();
        UUID opTombstone = UUID.randomUUID();
        var relTombstone = service.releaseBookingByOperation(booking1, opTombstone, "CLIENT_TIMEOUT");
        assertThat(relTombstone.released()).isTrue();
        var lateAlloc = service.allocateTechnicianForBooking(opTombstone, "op-" + opTombstone, booking1,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID, "AC", start, end,
                ProviderDataInitializer.PROVIDER_1_ID, true, ProviderDataInitializer.DEMO_TECH_ID,
                null, java.util.Set.of(), null, false, 0L);
        assertThat(lateAlloc.allocated()).isFalse();
        assertThat(lateAlloc.failureReason()).isEqualTo("OPERATION_ALREADY_RELEASED");

        // 2. Same operationId after ALLOCATED returns cached allocation; Release by same operationId releases it
        UUID opSuccess = UUID.randomUUID();
        var alloc1 = service.allocateTechnicianForBooking(opSuccess, "op-" + opSuccess, booking1,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID, "AC", start, end,
                ProviderDataInitializer.PROVIDER_1_ID, true, ProviderDataInitializer.DEMO_TECH_ID,
                null, java.util.Set.of(), null, false, 0L);
        assertThat(alloc1.allocated()).isTrue();
        var alloc1Replay = service.allocateTechnicianForBooking(opSuccess, "op-" + opSuccess, booking1,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID, "AC", start, end,
                ProviderDataInitializer.PROVIDER_1_ID, true, ProviderDataInitializer.DEMO_TECH_ID,
                null, java.util.Set.of(), null, false, 0L);
        assertThat(alloc1Replay.allocationId()).isEqualTo(alloc1.allocationId());

        // Release with a DIFFERENT operationId must NOT release opSuccess's allocation
        UUID opOther = UUID.randomUUID();
        service.releaseBookingByOperation(booking1, opOther, "OTHER_OP");
        var opSuccessAgain = service.releaseBookingByOperation(booking1, opSuccess, "COMPENSATE");
        assertThat(opSuccessAgain.released()).isTrue();

        // 3. Failed operationId returns cached failure even after slot becomes free
        UUID bookingFail = UUID.randomUUID();
        UUID opFail = UUID.randomUUID();
        Instant emptyStart = start.plus(10, DAYS);
        var fail1 = service.allocateTechnicianForBooking(opFail, "op-" + opFail, bookingFail,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID, "AC", emptyStart, emptyStart.plusSeconds(1800),
                ProviderDataInitializer.PROVIDER_1_ID, true, ProviderDataInitializer.DEMO_TECH_ID,
                null, java.util.Set.of(), null, false, 0L);
        assertThat(fail1.allocated()).isFalse();
        var fail2 = service.allocateTechnicianForBooking(opFail, "op-" + opFail, bookingFail,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID, "AC", start, end,
                ProviderDataInitializer.PROVIDER_1_ID, true, ProviderDataInitializer.DEMO_TECH_ID,
                null, java.util.Set.of(), null, false, 0L);
        assertThat(fail2.allocated()).isFalse();
        assertThat(fail2.failureReason()).isEqualTo(fail1.failureReason());
    }

    @Test void bookingSpanningAdjacentRecurringAndManualWindowsIsEligibleAndAllocated() {
        Instant base = Instant.now().truncatedTo(SECONDS).plus(75, DAYS);
        Instant split = base.plusSeconds(3600);
        Instant end = split.plusSeconds(3600);
        windows.saveAndFlush(ScheduleWindow.builder()
                .id(UUID.randomUUID())
                .technicianId(ProviderDataInitializer.DEMO_TECH_ID)
                .startsAt(base)
                .endsAt(split)
                .status("AVAILABLE")
                .source(ScheduleReconciliationService.SOURCE_RECURRING)
                .createdAt(Instant.now())
                .build());
        service.createScheduleWindow(
                ProviderDataInitializer.DEMO_TECH_ID.toString(),
                orgAdminActor(ProviderDataInitializer.PROVIDER_1_ID),
                new CreateScheduleWindowRequest(split, end));

        Instant reqStart = base.plusSeconds(1800);
        Instant reqEnd = split.plusSeconds(1800);
        var availability = service.listBookingTechnicianAvailability(
                UUID.randomUUID(),
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID,
                ProviderDataInitializer.PROVIDER_1_ID,
                "AC",
                reqStart,
                reqEnd,
                false);
        assertThat(availability)
                .filteredOn(c -> c.technicianId().equals(ProviderDataInitializer.DEMO_TECH_ID))
                .singleElement()
                .satisfies(c -> assertThat(c.unavailableReason()).isEmpty());

        UUID bookingId = UUID.randomUUID();
        var alloc = service.allocateTechnicianForBooking(null,
                "span-" + bookingId,
                bookingId,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID,
                "AC",
                reqStart,
                reqEnd,
                ProviderDataInitializer.PROVIDER_1_ID,
                true,
                ProviderDataInitializer.DEMO_TECH_ID,
                null, java.util.Set.of(), null, false, 0L);
        assertThat(alloc.allocated()).isTrue();
        assertThat(windows.findByAllocatedBookingId(bookingId))
                .singleElement()
                .satisfies(w -> {
                    assertThat(w.getStartsAt()).isEqualTo(reqStart);
                    assertThat(w.getEndsAt()).isEqualTo(reqEnd);
                });
        assertThat(windows.findAvailableCovering(ProviderDataInitializer.DEMO_TECH_ID, base, reqStart)).isNotEmpty();
        assertThat(windows.findAvailableCovering(ProviderDataInitializer.DEMO_TECH_ID, reqEnd, end)).isNotEmpty();
    }
}
