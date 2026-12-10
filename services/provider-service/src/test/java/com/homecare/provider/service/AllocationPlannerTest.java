package com.homecare.provider.service;

import static com.homecare.provider.service.AllocationPlanner.SolverStatus.INFEASIBLE;
import static com.homecare.provider.service.AllocationPlanner.SolverStatus.UNKNOWN;
import static java.time.temporal.ChronoUnit.MINUTES;
import static org.assertj.core.api.Assertions.assertThat;

import com.homecare.provider.entity.ScheduleWindow;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.entity.TechnicianAllocation;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AllocationPlannerTest {

    private static final Instant START = Instant.parse("2030-06-01T02:00:00Z");
    private static final Instant END = START.plus(60, MINUTES);
    private static final Instant FREEZE_THRESHOLD = START.minus(120, MINUTES);

    @Test
    void reportsUnknownWhenThreeMovableBookingsCouldBeReassigned() {
        Technician host = technician();
        Technician alternate = technician();
        var first = allocation(host, START, START.plus(20, MINUTES), "PLANNED");
        var second = allocation(host, first.getEndsAt(), START.plus(40, MINUTES), "PLANNED");
        var third = allocation(host, second.getEndsAt(), END, "PLANNED");

        var result = solve(
                host, List.of(host, alternate),
                Map.of(host.getId(), List.of(booked(first), booked(second), booked(third)),
                        alternate.getId(), List.of(available(START, END))),
                Map.of(host.getId(), List.of(first, second, third)), (allocation, target) -> true);

        assertThat(result.status()).isEqualTo(UNKNOWN);
        assertThat(result.replannedMoves()).isEmpty();
    }

    @Test
    void reportsUnknownWhenASecondMoveCouldFreeTheOnlyEligibleAlternate() {
        Technician host = technician();
        Technician alternate = technician();
        Technician free = technician();
        var onHost = allocation(host, START, END, "PLANNED");
        var onAlternate = allocation(alternate, START, END, "PLANNED");

        var result = solve(
                host, List.of(host, alternate, free),
                Map.of(host.getId(), List.of(booked(onHost)), alternate.getId(), List.of(booked(onAlternate)),
                        free.getId(), List.of(available(START, END))),
                Map.of(host.getId(), List.of(onHost), alternate.getId(), List.of(onAlternate)),
                (allocation, target) -> allocation == onHost ? target == alternate : target == free);

        assertThat(result.status()).isEqualTo(UNKNOWN);
        assertThat(result.replannedMoves()).isEmpty();
    }

    @Test
    void doesNotMoveAnOfferedBookingEvenWhenAnAlternateIsAvailable() {
        Technician host = technician();
        Technician alternate = technician();
        var offered = allocation(host, START, END, "OFFERED");

        var result = solve(
                host, List.of(host, alternate),
                Map.of(host.getId(), List.of(booked(offered)), alternate.getId(), List.of(available(START, END))),
                Map.of(host.getId(), List.of(offered)), (allocation, target) -> true);

        assertThat(result.status()).isEqualTo(INFEASIBLE);
        assertThat(result.replannedMoves()).isEmpty();
    }

    @Test
    void doesNotMoveABookingToAnAlternateWhoseShiftMissesItsPrepBuffer() {
        Technician host = technician();
        Technician alternate = technician();
        var planned = allocation(host, START, END, "PLANNED");
        planned.setEffectiveStartsAt(START.minus(10, MINUTES));

        var result = solve(
                host, List.of(host, alternate),
                Map.of(host.getId(), List.of(booked(planned)), alternate.getId(), List.of(available(START, END))),
                Map.of(host.getId(), List.of(planned)), (allocation, target) -> true);

        assertThat(result.status()).isEqualTo(INFEASIBLE);
        assertThat(result.replannedMoves()).isEmpty();
    }

    private static AllocationPlanner.SolverResult solve(
            Technician host,
            List<Technician> allTechnicians,
            Map<UUID, List<ScheduleWindow>> windows,
            Map<UUID, List<TechnicianAllocation>> allocations,
            AllocationPlanner.ReplanCandidateFilter eligible) {
        return AllocationPlanner.planWithBoundedReplan(
                START, END, START, END, List.of(host), allTechnicians, windows, allocations, eligible,
                FREEZE_THRESHOLD, System.nanoTime() + 1_000_000_000L);
    }

    private static Technician technician() {
        return Technician.builder().id(UUID.randomUUID()).build();
    }

    private static TechnicianAllocation allocation(Technician technician, Instant start, Instant end, String status) {
        return TechnicianAllocation.builder().bookingId(UUID.randomUUID()).technicianId(technician.getId())
                .serviceCategory("ELECTRICAL").assignmentStatus(status).startsAt(start).endsAt(end).build();
    }

    private static ScheduleWindow booked(TechnicianAllocation allocation) {
        return ScheduleWindow.builder().allocatedBookingId(allocation.getBookingId()).status("BOOKED")
                .startsAt(allocation.getStartsAt()).endsAt(allocation.getEndsAt()).build();
    }

    private static ScheduleWindow available(Instant start, Instant end) {
        return ScheduleWindow.builder().status("AVAILABLE").startsAt(start).endsAt(end).build();
    }
}
