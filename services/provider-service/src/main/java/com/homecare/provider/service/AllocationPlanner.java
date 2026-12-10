package com.homecare.provider.service;

import com.homecare.provider.config.ProviderScheduleProperties;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.ScheduleWindow;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.entity.TechnicianAllocation;
import com.homecare.provider.service.IntervalMath.TimeRange;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pure helper for schedule buffer resolution, deterministic PostgreSQL advisory lock keys,
 * technician area matching, and deadline-bounded bipartite allocation planning (MRV + augmenting swap).
 */
final class AllocationPlanner {

    static final ZoneId VN_ZONE = ZoneId.of(ScheduleReconciliationService.DEFAULT_TIMEZONE);

    private AllocationPlanner() {
    }

    enum SolverStatus {
        FEASIBLE,
        INFEASIBLE,
        UNKNOWN
    }

    record BufferPolicy(int prepMinutes, int travelMinutes, int cleanupMinutes) {
        int preBufferMinutes() {
            return Math.max(0, prepMinutes) + Math.max(0, travelMinutes);
        }

        int postBufferMinutes() {
            return Math.max(0, cleanupMinutes);
        }

        Instant effectiveStart(Instant startsAt) {
            return startsAt.minus(preBufferMinutes(), ChronoUnit.MINUTES);
        }

        Instant effectiveEnd(Instant endsAt) {
            return endsAt.plus(postBufferMinutes(), ChronoUnit.MINUTES);
        }
    }

    record CandidateMove(
            TechnicianAllocation movedAllocation,
            Technician targetTechnician) {
    }

    record SolverResult(
            SolverStatus status,
            Technician chosenTechnician,
            List<CandidateMove> replannedMoves,
            String reason) {
    }

    static BufferPolicy resolveBuffer(ProviderEntity provider, ProviderScheduleProperties props) {
        int prep = provider != null && provider.getBufferPrepMinutes() != null
                ? provider.getBufferPrepMinutes()
                : props.getDefaultBufferPrepMinutes();
        int travel = provider != null && provider.getBufferTravelMinutes() != null
                ? provider.getBufferTravelMinutes()
                : props.getDefaultBufferTravelMinutes();
        int cleanup = provider != null && provider.getBufferCleanupMinutes() != null
                ? provider.getBufferCleanupMinutes()
                : props.getDefaultBufferCleanupMinutes();
        return new BufferPolicy(Math.max(0, prep), Math.max(0, travel), Math.max(0, cleanup));
    }

    static List<Long> lockKeysForInterval(UUID providerId, Instant start, Instant end) {
        if (providerId == null || start == null || end == null || !end.isAfter(start)) {
            return List.of();
        }
        LocalDate fromDate = start.atZone(VN_ZONE).toLocalDate();
        LocalDate toDate = end.minusNanos(1).atZone(VN_ZONE).toLocalDate();
        List<Long> keys = new ArrayList<>();
        for (LocalDate d = fromDate; !d.isAfter(toDate); d = d.plusDays(1)) {
            keys.add(advisoryLockKey(providerId, d));
        }
        return keys;
    }

    static long advisoryLockKey(UUID providerId, LocalDate localDate) {
        long h = providerId.getMostSignificantBits() ^ (providerId.getLeastSignificantBits() * 0x9E3779B97F4A7C15L);
        h ^= localDate.toEpochDay() * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        return h ^ (h >>> 31);
    }

    static List<String> parseAreaCodes(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        Set<String> codes = new LinkedHashSet<>();
        for (String token : raw.split(",")) {
            String trimmed = token.trim().toUpperCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                codes.add(trimmed);
            }
        }
        return List.copyOf(codes);
    }

    static String serializeAreaCodes(List<String> codes) {
        if (codes == null || codes.isEmpty()) {
            return null;
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String code : codes) {
            if (code != null && !code.isBlank()) {
                normalized.add(code.trim().toUpperCase(Locale.ROOT));
            }
        }
        return normalized.isEmpty() ? null : String.join(",", normalized);
    }

    static boolean matchesServiceArea(Technician tech, String areaCodesCsv) {
        List<String> techAreas = parseAreaCodes(tech != null ? tech.getServiceAreaCodes() : null);
        if (techAreas.isEmpty()) {
            return true;
        }
        List<String> requiredAreas = parseAreaCodes(areaCodesCsv);
        if (requiredAreas.isEmpty()) {
            return true;
        }
        return techAreas.stream().anyMatch(requiredAreas::contains);
    }

    static int specialtyBreadth(Technician tech) {
        return SpecialtyMatcher.parseSpecialties(tech != null ? tech.getSpecialties() : "").size();
    }

    static boolean isFrozenOrCommitted(TechnicianAllocation alloc, Instant freezeThreshold) {
        if (alloc == null) {
            return true;
        }
        String aStatus = alloc.getAssignmentStatus();
        if ("COMMITTED".equalsIgnoreCase(aStatus)) {
            return true;
        }
        return alloc.getStartsAt() != null && !alloc.getStartsAt().isAfter(freezeThreshold);
    }

    /**
     * Checks if a candidate technician has continuous AVAILABLE windows covering [reqStart, reqEnd)
     * once movable allocations (being shifted away) are temporarily treated as AVAILABLE.
     */
    static boolean hasContinuousScheduleIfReleased(
            List<ScheduleWindow> techWindows,
            List<TechnicianAllocation> techActiveAllocations,
            Set<UUID> allocationsBeingMoved,
            Instant reqStart,
            Instant reqEnd,
            Instant reqEffectiveStart,
            Instant reqEffectiveEnd) {
        List<TimeRange> freeRanges = new ArrayList<>();
        for (ScheduleWindow w : techWindows) {
            boolean usable = "AVAILABLE".equalsIgnoreCase(w.getStatus())
                    || (w.getAllocatedBookingId() != null && allocationsBeingMoved.contains(w.getAllocatedBookingId()));
            if (usable && w.getEndsAt().isAfter(reqStart) && w.getStartsAt().isBefore(reqEnd)) {
                freeRanges.add(new TimeRange(w.getStartsAt(), w.getEndsAt()));
            }
        }
        if (!IntervalMath.isCoveredBy(new TimeRange(reqStart, reqEnd), IntervalMath.merge(freeRanges))) {
            return false;
        }
        for (TechnicianAllocation existing : techActiveAllocations) {
            if (allocationsBeingMoved.contains(existing.getBookingId())) {
                continue;
            }
            Instant existEffStart = existing.getEffectiveStartsAt() != null ? existing.getEffectiveStartsAt() : existing.getStartsAt();
            Instant existEffEnd = existing.getEffectiveEndsAt() != null ? existing.getEffectiveEndsAt() : existing.getEndsAt();
            if (existEffStart.isBefore(reqEffectiveEnd) && existEffEnd.isAfter(reqEffectiveStart)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Finds a bounded augmenting-path swap plan over uncommitted, non-frozen allocations so that
     * scarce multi-skill technicians can be freed for the incoming booking.
     */
    static SolverResult planWithBoundedReplan(
            Instant reqStart,
            Instant reqEnd,
            Instant reqEffectiveStart,
            Instant reqEffectiveEnd,
            List<Technician> qualifiedAreaCandidates,
            List<Technician> allProviderTechnicians,
            Map<UUID, List<ScheduleWindow>> windowsByTech,
            Map<UUID, List<TechnicianAllocation>> activeAllocsByTech,
            ReplanCandidateFilter targetEligibleCheck,
            Instant freezeThreshold,
            long deadlineNano) {
        // Order host candidates by least specialty breadth + load.
        List<Technician> orderedCandidates = qualifiedAreaCandidates.stream()
                .sorted(Comparator
                        .comparingInt(AllocationPlanner::specialtyBreadth)
                        .thenComparingInt(Technician::getActiveAllocations)
                        .thenComparing(Technician::getId))
                .toList();
        List<Technician> orderedAltPool = allProviderTechnicians.stream()
                .sorted(Comparator
                        .comparingInt(AllocationPlanner::specialtyBreadth)
                        .thenComparingInt(Technician::getActiveAllocations)
                        .thenComparing(Technician::getId))
                .toList();

        for (Technician hostTech : orderedCandidates) {
            if (System.nanoTime() >= deadlineNano) {
                return new SolverResult(SolverStatus.UNKNOWN, null, List.of(), "ALLOCATION_SOLVER_TIMEOUT");
            }
            List<ScheduleWindow> hostWindows = windowsByTech.getOrDefault(hostTech.getId(), List.of());
            List<TechnicianAllocation> hostAllocs = activeAllocsByTech.getOrDefault(hostTech.getId(), List.of());

            List<TechnicianAllocation> blocking = new ArrayList<>();
            boolean blockedByFixed = false;
            for (TechnicianAllocation alloc : hostAllocs) {
                Instant aEffStart = alloc.getEffectiveStartsAt() != null ? alloc.getEffectiveStartsAt() : alloc.getStartsAt();
                Instant aEffEnd = alloc.getEffectiveEndsAt() != null ? alloc.getEffectiveEndsAt() : alloc.getEndsAt();
                if (aEffStart.isBefore(reqEffectiveEnd) && aEffEnd.isAfter(reqEffectiveStart)) {
                    if (isFrozenOrCommitted(alloc, freezeThreshold)
                            || (alloc.getServiceId() == null && (alloc.getServiceCategory() == null || alloc.getServiceCategory().isBlank()))) {
                        blockedByFixed = true;
                        break;
                    }
                    blocking.add(alloc);
                }
            }
            if (blockedByFixed || blocking.isEmpty() || blocking.size() > 2) {
                continue;
            }

            Set<UUID> movedBookingIds = new LinkedHashSet<>();
            for (TechnicianAllocation b : blocking) {
                movedBookingIds.add(b.getBookingId());
            }
            if (!hasContinuousScheduleIfReleased(
                    hostWindows, hostAllocs, movedBookingIds,
                    reqStart, reqEnd, reqEffectiveStart, reqEffectiveEnd)) {
                continue;
            }

            // MRV: try moving the blocking booking with fewest alternate candidates first.
            Map<UUID, List<Technician>> targetsPerBlocking = new HashMap<>();
            boolean allHaveTargets = true;
            for (TechnicianAllocation blockedAlloc : blocking) {
                if (System.nanoTime() >= deadlineNano) {
                    return new SolverResult(SolverStatus.UNKNOWN, null, List.of(), "ALLOCATION_SOLVER_TIMEOUT");
                }
                List<Technician> targets = new ArrayList<>();
                for (Technician alt : orderedAltPool) {
                    if (alt.getId().equals(hostTech.getId())) {
                        continue;
                    }
                    if (!targetEligibleCheck.isEligible(blockedAlloc, alt)) {
                        continue;
                    }
                    Instant bEffStart = blockedAlloc.getEffectiveStartsAt() != null
                            ? blockedAlloc.getEffectiveStartsAt() : blockedAlloc.getStartsAt();
                    Instant bEffEnd = blockedAlloc.getEffectiveEndsAt() != null
                            ? blockedAlloc.getEffectiveEndsAt() : blockedAlloc.getEndsAt();
                    if (hasContinuousScheduleIfReleased(
                            windowsByTech.getOrDefault(alt.getId(), List.of()),
                            activeAllocsByTech.getOrDefault(alt.getId(), List.of()),
                            Set.of(),
                            blockedAlloc.getStartsAt(),
                            blockedAlloc.getEndsAt(),
                            bEffStart,
                            bEffEnd)) {
                        targets.add(alt);
                    }
                }
                if (targets.isEmpty()) {
                    allHaveTargets = false;
                    break;
                }
                targetsPerBlocking.put(blockedAlloc.getBookingId(), targets);
            }
            if (!allHaveTargets) {
                continue;
            }

            List<TechnicianAllocation> sortedBlocking = blocking.stream()
                    .sorted(Comparator.comparingInt(b -> targetsPerBlocking.get(b.getBookingId()).size()))
                    .toList();
            List<CandidateMove> plannedMoves = new ArrayList<>();
            Map<UUID, List<TechnicianAllocation>> simulatedAltAllocs = new HashMap<>();
            boolean validCombo = true;
            for (TechnicianAllocation b : sortedBlocking) {
                Technician chosenAlt = null;
                for (Technician alt : targetsPerBlocking.get(b.getBookingId())) {
                    List<TechnicianAllocation> altList = new ArrayList<>(
                            simulatedAltAllocs.getOrDefault(alt.getId(), activeAllocsByTech.getOrDefault(alt.getId(), List.of())));
                    Instant bEffStart = b.getEffectiveStartsAt() != null ? b.getEffectiveStartsAt() : b.getStartsAt();
                    Instant bEffEnd = b.getEffectiveEndsAt() != null ? b.getEffectiveEndsAt() : b.getEndsAt();
                    if (hasContinuousScheduleIfReleased(
                            windowsByTech.getOrDefault(alt.getId(), List.of()),
                            altList,
                            Set.of(),
                            b.getStartsAt(),
                            b.getEndsAt(),
                            bEffStart,
                            bEffEnd)) {
                        chosenAlt = alt;
                        altList.add(b);
                        simulatedAltAllocs.put(alt.getId(), altList);
                        break;
                    }
                }
                if (chosenAlt == null) {
                    validCombo = false;
                    break;
                }
                plannedMoves.add(new CandidateMove(b, chosenAlt));
            }
            if (validCombo && plannedMoves.size() == blocking.size()) {
                return new SolverResult(SolverStatus.FEASIBLE, hostTech, List.copyOf(plannedMoves), "");
            }
        }
        return new SolverResult(SolverStatus.INFEASIBLE, null, List.of(), "NO_AVAILABLE_TECHNICIAN");
    }

    @FunctionalInterface
    interface ReplanCandidateFilter {
        boolean isEligible(TechnicianAllocation existingAlloc, Technician alternateTech);
    }
}
