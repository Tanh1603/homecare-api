package com.homecare.provider.service;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.provider.config.ProviderScheduleProperties;
import com.homecare.provider.dto.ProviderDtos.AvailabilityReason;
import com.homecare.provider.dto.ProviderDtos.OperatingBounds;
import com.homecare.provider.dto.ProviderDtos.RequestedWindowStatus;
import com.homecare.provider.dto.ProviderDtos.ServiceAvailabilityResponse;
import com.homecare.provider.dto.ProviderDtos.SuggestedWindow;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ScheduleException;
import com.homecare.provider.entity.ScheduleWindow;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.ServiceCoverageAreaEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.entity.TechnicianAllocation;
import com.homecare.provider.entity.WeeklyScheduleRule;
import com.homecare.provider.exception.ProviderErrorCode;
import com.homecare.provider.organization.entity.OrganizationEntity;
import com.homecare.provider.organization.entity.OrganizationStatus;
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
import com.homecare.provider.service.AllocationPlanner.BufferPolicy;
import com.homecare.provider.service.IntervalMath.TimeRange;
import com.homecare.provider.service.ServiceAvailabilityCache.AnonymizedTechSlots;
import com.homecare.provider.service.ServiceAvailabilityCache.AvailabilityDaySnapshot;
import com.homecare.provider.service.ServiceAvailabilityCache.EpochRange;
import com.homecare.provider.service.ServiceAvailabilityCache.SnapshotOutcome;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Read-only, aggregate service-level availability projection reusing TechnicianCalendarService's
 * schedule model, QualificationEligibilityService, and AllocationPlanner buffer rules.
 * Never exposes technician IDs, names, or headcounts.
 */
@Service
@RequiredArgsConstructor
public class ProviderAvailabilityService {

    public static final int MAX_HORIZON_DAYS = 30;
    public static final int MAX_SUGGESTED_WINDOWS = 6;
    public static final int LOOKAHEAD_DAYS = 3;

    private static final ZoneId VN_ZONE = ZoneId.of(ScheduleReconciliationService.DEFAULT_TIMEZONE);
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    private final ServiceOfferingRepository offeringRepository;
    private final ServiceCategoryRepository categoryRepository;
    private final ProviderRepository providerRepository;
    private final OrganizationRepository organizationRepository;
    private final ServiceCoverageAreaRepository coverageAreaRepository;
    private final TechnicianRepository technicianRepository;
    private final WeeklyScheduleRuleRepository weeklyRuleRepository;
    private final ScheduleExceptionRepository exceptionRepository;
    private final ScheduleWindowRepository scheduleWindowRepository;
    private final TechnicianAllocationRepository allocationRepository;
    private final QualificationEligibilityService qualificationEligibilityService;
    private final ScheduleReconciliationService reconciliationService;
    private final ProviderScheduleProperties scheduleProperties;
    private final Clock clock;

    @Autowired(required = false)
    private ServiceAvailabilityCache availabilityCache;

    private TransactionOperations readOnlyTransactionOperations;

    @Autowired(required = false)
    void setTransactionManager(PlatformTransactionManager transactionManager) {
        if (transactionManager != null) {
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            template.setReadOnly(true);
            this.readOnlyTransactionOperations = template;
        }
    }

    void setAvailabilityCache(ServiceAvailabilityCache availabilityCache) {
        this.availabilityCache = availabilityCache;
    }

    public ServiceAvailabilityResponse getServiceAvailability(
            UUID serviceId,
            LocalDate date,
            OffsetDateTime startsAt,
            OffsetDateTime endsAt,
            String provinceCode,
            String wardCode) {
        if (serviceId == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "serviceId không được để trống.");
        }
        if (date == null && startsAt == null) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Cần truyền ít nhất một tham số date hoặc startsAt.");
        }
        if (endsAt != null && startsAt == null) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Không thể truyền endsAt khi thiếu startsAt.");
        }
        if (startsAt != null && endsAt != null && !endsAt.isAfter(startsAt)) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Thời gian kết thúc (endsAt) phải lớn hơn thời gian bắt đầu (startsAt).");
        }

        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, VN_ZONE);
        LocalDate maxAllowedDate = today.plusDays(MAX_HORIZON_DAYS);

        LocalDate targetDate = date != null ? date : startsAt.atZoneSameInstant(VN_ZONE).toLocalDate();
        if (targetDate.isBefore(today) || targetDate.isAfter(maxAllowedDate)) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Ngày tra cứu phải nằm trong khoảng từ hôm nay đến " + MAX_HORIZON_DAYS + " ngày tới.");
        }
        if (startsAt != null) {
            if (startsAt.toInstant().isBefore(now.minusSeconds(60))) {
                throw new DomainException(
                        CommonErrorCode.VALIDATION_FAILED,
                        "Thời gian bắt đầu không được nằm trong quá khứ.");
            }
            LocalDate startDateVn = startsAt.atZoneSameInstant(VN_ZONE).toLocalDate();
            if (startDateVn.isBefore(today) || startDateVn.isAfter(maxAllowedDate)) {
                throw new DomainException(
                        CommonErrorCode.VALIDATION_FAILED,
                        "Thời gian bắt đầu phải nằm trong khoảng từ hôm nay đến " + MAX_HORIZON_DAYS + " ngày tới.");
            }
            if (date != null && !startDateVn.equals(date)) {
                throw new DomainException(
                        CommonErrorCode.VALIDATION_FAILED,
                        "Tham số date và startsAt phải thuộc cùng một ngày theo múi giờ " + VN_ZONE.getId() + ".");
            }
        }

        String normProvince = blankToNull(provinceCode);
        String normWard = blankToNull(wardCode);
        String cacheKey = ServiceAvailabilityCache.buildKey(serviceId, targetDate, normProvince, normWard);

        // Read-only JDBC transaction runs strictly inside the cache-miss loader so Redis cache hits
        // acquire zero HikariCP database connections.
        Supplier<AvailabilityDaySnapshot> dbLoader = () -> executeReadOnly(
                () -> loadDaySnapshot(serviceId, targetDate, normProvince, normWard, now, today, maxAllowedDate));
        AvailabilityDaySnapshot snapshot = availabilityCache != null
                ? availabilityCache.getOrLoad(cacheKey, dbLoader)
                : dbLoader.get();

        return assembleResponse(snapshot, targetDate, startsAt, endsAt, now);
    }

    private AvailabilityDaySnapshot executeReadOnly(Supplier<AvailabilityDaySnapshot> loader) {
        if (readOnlyTransactionOperations == null) {
            return loader.get();
        }
        return readOnlyTransactionOperations.execute(status -> loader.get());
    }

    private AvailabilityDaySnapshot loadDaySnapshot(
            UUID serviceId,
            LocalDate targetDate,
            String normProvince,
            String normWard,
            Instant now,
            LocalDate today,
            LocalDate maxAllowedDate) {
        ServiceOffering offering = offeringRepository.findById(serviceId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.SERVICE_NOT_FOUND));
        if (!offering.isActive()
                || offering.isDeleted()
                || offering.getPublicationStatus() != PublicationStatus.PUBLISHED) {
            throw new DomainException(ProviderErrorCode.SERVICE_NOT_FOUND);
        }

        int durationMinutes = offering.getEstimatedDurationMinutes() > 0
                ? offering.getEstimatedDurationMinutes()
                : 60;
        UUID providerId = offering.getProviderId();

        if (normProvince != null || normWard != null) {
            if (!isOfferingCoveredAt(offering.getId(), normProvince, normWard)) {
                return AvailabilityDaySnapshot.outOfCoverage(offering.getId(), providerId, durationMinutes);
            }
        }

        boolean categoryActive = categoryRepository
                .findByCodeIgnoreCase(ServiceCategoryEntity.normalizeCode(offering.getCategory()))
                .map(ServiceCategoryEntity::isActive)
                .orElse(false);
        ProviderEntity provider = providerRepository.findById(providerId).orElse(null);
        if (!categoryActive
                || !isProviderActiveAndApproved(provider)
                || !qualificationEligibilityService.isEligibleAt(providerId, offering.getCategory(), now)) {
            return AvailabilityDaySnapshot.providerIneligible(offering.getId(), providerId, durationMinutes);
        }

        List<Technician> activeTechs = technicianRepository.findByProviderIdAndStatus(
                providerId, EntityStatus.ACTIVE.name());
        Map<UUID, Boolean> techQualById = activeTechs.isEmpty()
                ? Map.of()
                : qualificationEligibilityService.evaluateTechniciansQualifiedForCategory(
                        activeTechs, offering.getCategory(), now);
        String areaCsv = AllocationPlanner.serializeAreaCodes(
                Arrays.asList(normProvince != null ? normProvince : "", normWard != null ? normWard : ""));
        List<Technician> qualifiedTechs = activeTechs.stream()
                .filter(tech -> SpecialtyMatcher.matchesCategory(tech.getSpecialties(), offering.getCategory()))
                .filter(tech -> techQualById.getOrDefault(tech.getId(), false))
                .filter(tech -> AllocationPlanner.matchesServiceArea(tech, areaCsv))
                .toList();

        if (qualifiedTechs.isEmpty()) {
            return AvailabilityDaySnapshot.noAvailableTechnician(offering.getId(), providerId, durationMinutes);
        }

        LocalDate maxScanDate = targetDate.plusDays(LOOKAHEAD_DAYS);
        if (maxScanDate.isAfter(maxAllowedDate)) {
            maxScanDate = maxAllowedDate;
        }
        LocalDate horizonEnd = today.plusDays(Math.max(1, reconciliationService.getHorizonDays()) - 1L);

        List<UUID> techIds = qualifiedTechs.stream().map(Technician::getId).toList();
        Map<UUID, List<WeeklyScheduleRule>> rulesByTech = new HashMap<>();
        Map<UUID, Map<LocalDate, List<ScheduleException>>> exceptionsByTechAndDate = new HashMap<>();
        if (maxScanDate.isAfter(horizonEnd)) {
            for (WeeklyScheduleRule rule : weeklyRuleRepository.findByTechnicianIdInOrderByEffectiveFromAsc(techIds)) {
                rulesByTech.computeIfAbsent(rule.getTechnicianId(), k -> new ArrayList<>()).add(rule);
            }
            for (ScheduleException ex : exceptionRepository
                    .findByTechnicianIdInAndLocalDateBetweenOrderByLocalDateAscStartTimeAsc(
                            techIds, targetDate, maxScanDate)) {
                exceptionsByTechAndDate
                        .computeIfAbsent(ex.getTechnicianId(), k -> new HashMap<>())
                        .computeIfAbsent(ex.getLocalDate(), k -> new ArrayList<>())
                        .add(ex);
            }
        }

        Instant broadStart = targetDate.minusDays(1).atStartOfDay(VN_ZONE).toInstant();
        Instant broadEnd = maxScanDate.plusDays(2).atStartOfDay(VN_ZONE).toInstant();
        Map<UUID, List<ScheduleWindow>> windowsByTech = new HashMap<>();
        for (ScheduleWindow w : scheduleWindowRepository.findOverlappingForTechnicians(
                techIds, broadStart, broadEnd)) {
            windowsByTech.computeIfAbsent(w.getTechnicianId(), k -> new ArrayList<>()).add(w);
        }

        Map<UUID, List<TimeRange>> bookedAllocsByTech = new HashMap<>();
        for (TechnicianAllocation alloc : allocationRepository.findActiveByProviderOverlapping(
                providerId, broadStart, broadEnd)) {
            Instant allocStart = alloc.getEffectiveStartsAt() != null
                    ? alloc.getEffectiveStartsAt()
                    : alloc.getStartsAt();
            Instant allocEnd = alloc.getEffectiveEndsAt() != null
                    ? alloc.getEffectiveEndsAt()
                    : alloc.getEndsAt();
            if (allocStart != null && allocEnd != null && allocEnd.isAfter(allocStart)) {
                bookedAllocsByTech
                        .computeIfAbsent(alloc.getTechnicianId(), k -> new ArrayList<>())
                        .add(new TimeRange(allocStart, allocEnd));
            }
        }

        BufferPolicy buffer = AllocationPlanner.resolveBuffer(provider, scheduleProperties);
        int immediateThresholdMins = scheduleProperties.getImmediateBookingThresholdMinutes();

        // Compute target-date operating bounds and per-technician raw free intervals.
        Instant targetDayStart = targetDate.atStartOfDay(VN_ZONE).toInstant();
        Instant targetDayEnd = targetDate.plusDays(1).atStartOfDay(VN_ZONE).toInstant();
        Instant minWorkStart = null;
        Instant maxWorkEnd = null;
        Map<UUID, List<TimeRange>> targetDayFreeByTech = new HashMap<>();
        List<AnonymizedTechSlots> anonymizedTechSlots = new ArrayList<>(qualifiedTechs.size());

        for (Technician tech : qualifiedTechs) {
            TechDayProjection proj = projectTechDay(
                    targetDate,
                    horizonEnd,
                    rulesByTech.getOrDefault(tech.getId(), List.of()),
                    exceptionsByTechAndDate.getOrDefault(tech.getId(), Map.of()).getOrDefault(targetDate, List.of()),
                    windowsByTech.getOrDefault(tech.getId(), List.of()),
                    bookedAllocsByTech.getOrDefault(tech.getId(), List.of()));
            for (TimeRange wr : proj.workingRanges()) {
                Instant clippedStart = wr.start().isBefore(targetDayStart) ? targetDayStart : wr.start();
                Instant clippedEnd = wr.end().isAfter(targetDayEnd) ? targetDayEnd : wr.end();
                if (!clippedEnd.isAfter(clippedStart)) {
                    continue;
                }
                if (minWorkStart == null || clippedStart.isBefore(minWorkStart)) {
                    minWorkStart = clippedStart;
                }
                if (maxWorkEnd == null || clippedEnd.isAfter(maxWorkEnd)) {
                    maxWorkEnd = clippedEnd;
                }
            }
            targetDayFreeByTech.put(tech.getId(), proj.freeRanges());
            List<EpochRange> freeEpochRanges = proj.freeRanges().stream()
                    .map(r -> new EpochRange(r.start().toEpochMilli(), r.end().toEpochMilli()))
                    .toList();
            anonymizedTechSlots.add(new AnonymizedTechSlots(tech.isOnline(), freeEpochRanges));
        }

        OperatingBounds operatingBounds = (minWorkStart != null && maxWorkEnd != null)
                ? new OperatingBounds(
                        formatLocalTime(minWorkStart, false),
                        formatLocalTime(maxWorkEnd, maxWorkEnd.equals(targetDayEnd)))
                : null;

        List<EpochRange> suggestedWindowRanges = computeSuggestedWindows(
                targetDate,
                maxScanDate,
                horizonEnd,
                now,
                durationMinutes,
                immediateThresholdMins,
                buffer,
                qualifiedTechs,
                rulesByTech,
                exceptionsByTechAndDate,
                windowsByTech,
                bookedAllocsByTech,
                targetDayFreeByTech);

        return new AvailabilityDaySnapshot(
                offering.getId(),
                providerId,
                SnapshotOutcome.AVAILABLE_DATA,
                durationMinutes,
                immediateThresholdMins,
                buffer.preBufferMinutes(),
                buffer.postBufferMinutes(),
                operatingBounds,
                minWorkStart != null ? minWorkStart.toEpochMilli() : null,
                maxWorkEnd != null ? maxWorkEnd.toEpochMilli() : null,
                anonymizedTechSlots,
                suggestedWindowRanges);
    }

    private ServiceAvailabilityResponse assembleResponse(
            AvailabilityDaySnapshot snapshot,
            LocalDate targetDate,
            OffsetDateTime startsAt,
            OffsetDateTime endsAt,
            Instant now) {
        int durationMinutes = snapshot.durationMinutes();
        Instant reqStart = startsAt != null ? startsAt.toInstant() : null;
        Instant reqEnd = startsAt != null
                ? (endsAt != null ? endsAt.toInstant() : reqStart.plus(durationMinutes, ChronoUnit.MINUTES))
                : null;
        OffsetDateTime reqStartVn = reqStart != null ? reqStart.atZone(VN_ZONE).toOffsetDateTime() : null;
        OffsetDateTime reqEndVn = reqEnd != null ? reqEnd.atZone(VN_ZONE).toOffsetDateTime() : null;

        if (snapshot.outcome() == SnapshotOutcome.OUT_OF_COVERAGE) {
            return new ServiceAvailabilityResponse(
                    snapshot.serviceId(),
                    snapshot.providerId(),
                    VN_ZONE.getId(),
                    targetDate,
                    false,
                    durationMinutes,
                    null,
                    reqStartVn != null
                            ? new RequestedWindowStatus(
                                    reqStartVn, reqEndVn, false, AvailabilityReason.OUT_OF_COVERAGE)
                            : null,
                    List.of());
        }
        if (snapshot.outcome() == SnapshotOutcome.PROVIDER_INELIGIBLE) {
            return new ServiceAvailabilityResponse(
                    snapshot.serviceId(),
                    snapshot.providerId(),
                    VN_ZONE.getId(),
                    targetDate,
                    true,
                    durationMinutes,
                    null,
                    reqStartVn != null
                            ? new RequestedWindowStatus(
                                    reqStartVn, reqEndVn, false, AvailabilityReason.PROVIDER_INELIGIBLE)
                            : null,
                    List.of());
        }
        if (snapshot.outcome() == SnapshotOutcome.NO_AVAILABLE_TECHNICIAN) {
            return new ServiceAvailabilityResponse(
                    snapshot.serviceId(),
                    snapshot.providerId(),
                    VN_ZONE.getId(),
                    targetDate,
                    true,
                    durationMinutes,
                    null,
                    reqStartVn != null
                            ? new RequestedWindowStatus(
                                    reqStartVn, reqEndVn, false, AvailabilityReason.NO_AVAILABLE_TECHNICIAN)
                            : null,
                    List.of());
        }

        RequestedWindowStatus requestedWindow = null;
        if (reqStart != null && reqEnd != null) {
            requestedWindow = evaluateRequestedWindow(
                    reqStart,
                    reqEnd,
                    reqStartVn,
                    reqEndVn,
                    now,
                    snapshot);
        }

        List<SuggestedWindow> suggestedWindows = snapshot.suggestedWindowRanges().stream()
                .map(r -> new SuggestedWindow(
                        Instant.ofEpochMilli(r.startEpochMilli()).atZone(VN_ZONE).toOffsetDateTime(),
                        Instant.ofEpochMilli(r.endEpochMilli()).atZone(VN_ZONE).toOffsetDateTime()))
                .toList();

        return new ServiceAvailabilityResponse(
                snapshot.serviceId(),
                snapshot.providerId(),
                VN_ZONE.getId(),
                targetDate,
                true,
                durationMinutes,
                snapshot.operatingBounds(),
                requestedWindow,
                suggestedWindows);
    }

    private RequestedWindowStatus evaluateRequestedWindow(
            Instant reqStart,
            Instant reqEnd,
            OffsetDateTime reqStartVn,
            OffsetDateTime reqEndVn,
            Instant now,
            AvailabilityDaySnapshot snapshot) {
        boolean immediate = !reqStart.isAfter(now.plus(snapshot.immediateThresholdMinutes(), ChronoUnit.MINUTES));
        Instant effStart = reqStart.minus(snapshot.preBufferMinutes(), ChronoUnit.MINUTES);
        Instant effEnd = reqEnd.plus(snapshot.postBufferMinutes(), ChronoUnit.MINUTES);
        TimeRange requiredBuffered = new TimeRange(effStart, effEnd);

        boolean anyAvailable = false;
        for (AnonymizedTechSlots techSlots : snapshot.techSlots()) {
            if (immediate && !techSlots.online()) {
                continue;
            }
            List<TimeRange> freeRanges = techSlots.freeRanges().stream()
                    .map(r -> new TimeRange(
                            Instant.ofEpochMilli(r.startEpochMilli()),
                            Instant.ofEpochMilli(r.endEpochMilli())))
                    .toList();
            if (IntervalMath.isCoveredBy(requiredBuffered, freeRanges)) {
                anyAvailable = true;
                break;
            }
        }

        if (anyAvailable) {
            return new RequestedWindowStatus(reqStartVn, reqEndVn, true, AvailabilityReason.AVAILABLE);
        }

        Instant minWorkStart = snapshot.minWorkStartEpochMilli() != null
                ? Instant.ofEpochMilli(snapshot.minWorkStartEpochMilli())
                : null;
        Instant maxWorkEnd = snapshot.maxWorkEndEpochMilli() != null
                ? Instant.ofEpochMilli(snapshot.maxWorkEndEpochMilli())
                : null;
        boolean outsideOperatingBounds = minWorkStart == null
                || maxWorkEnd == null
                || reqStart.isBefore(minWorkStart)
                || reqEnd.isAfter(maxWorkEnd);
        AvailabilityReason reason = outsideOperatingBounds
                ? AvailabilityReason.OUTSIDE_OPERATING_HOURS
                : AvailabilityReason.NO_AVAILABLE_TECHNICIAN;
        return new RequestedWindowStatus(reqStartVn, reqEndVn, false, reason);
    }

    private List<EpochRange> computeSuggestedWindows(
            LocalDate targetDate,
            LocalDate maxScanDate,
            LocalDate horizonEnd,
            Instant now,
            int durationMinutes,
            int immediateThresholdMins,
            BufferPolicy buffer,
            List<Technician> qualifiedTechs,
            Map<UUID, List<WeeklyScheduleRule>> rulesByTech,
            Map<UUID, Map<LocalDate, List<ScheduleException>>> exceptionsByTechAndDate,
            Map<UUID, List<ScheduleWindow>> windowsByTech,
            Map<UUID, List<TimeRange>> bookedAllocsByTech,
            Map<UUID, List<TimeRange>> targetDayFreeByTech) {
        for (LocalDate day = targetDate; !day.isAfter(maxScanDate); day = day.plusDays(1)) {
            List<TimeRange> bookableDayRanges = new ArrayList<>();
            Instant dayStart = day.atStartOfDay(VN_ZONE).toInstant();
            Instant dayEnd = day.plusDays(1).atStartOfDay(VN_ZONE).toInstant();

            for (Technician tech : qualifiedTechs) {
                List<TimeRange> rawFree = day.equals(targetDate)
                        ? targetDayFreeByTech.getOrDefault(tech.getId(), List.of())
                        : projectTechDay(
                                day,
                                horizonEnd,
                                rulesByTech.getOrDefault(tech.getId(), List.of()),
                                exceptionsByTechAndDate.getOrDefault(tech.getId(), Map.of())
                                        .getOrDefault(day, List.of()),
                                windowsByTech.getOrDefault(tech.getId(), List.of()),
                                bookedAllocsByTech.getOrDefault(tech.getId(), List.of())).freeRanges();

                // Offline technicians are rejected at exact now + immediateThresholdMinutes (<=),
                // so add 1s to keep every suggested start strictly past the immediate threshold.
                Instant earliestStartFloor = tech.isOnline()
                        ? now
                        : now.plus(immediateThresholdMins, ChronoUnit.MINUTES).plusSeconds(1);

                for (TimeRange free : rawFree) {
                    Instant bookStart = free.start().plus(buffer.preBufferMinutes(), ChronoUnit.MINUTES);
                    Instant bookEnd = free.end().minus(buffer.postBufferMinutes(), ChronoUnit.MINUTES);
                    if (bookStart.isBefore(dayStart)) {
                        bookStart = dayStart;
                    }
                    if (bookStart.isBefore(earliestStartFloor)) {
                        bookStart = earliestStartFloor;
                    }
                    if (bookEnd.isAfter(dayEnd)) {
                        bookEnd = dayEnd;
                    }
                    if (ChronoUnit.MINUTES.between(bookStart, bookEnd) < durationMinutes) {
                        continue;
                    }
                    bookableDayRanges.add(snapCleanWindow(bookStart, bookEnd, durationMinutes));
                }
            }

            List<TimeRange> merged = mergeDurationAware(bookableDayRanges, durationMinutes);
            if (!merged.isEmpty()) {
                return merged.stream()
                        .limit(MAX_SUGGESTED_WINDOWS)
                        .map(r -> new EpochRange(r.start().toEpochMilli(), r.end().toEpochMilli()))
                        .toList();
            }
        }
        return List.of();
    }

    /**
     * Merge per-technician bookable ranges ONLY when their valid start-time intervals
     * [start, end - duration] overlap or touch, so no phantom unbookable cross-technician
     * slot of length {@code durationMinutes} is ever synthesized.
     */
    static List<TimeRange> mergeDurationAware(List<TimeRange> ranges, int durationMinutes) {
        if (ranges == null || ranges.isEmpty()) {
            return List.of();
        }
        List<TimeRange> sorted = new ArrayList<>(ranges);
        sorted.sort(Comparator.comparing(TimeRange::start).thenComparing(TimeRange::end));
        List<TimeRange> result = new ArrayList<>();
        TimeRange current = sorted.getFirst();
        for (int i = 1; i < sorted.size(); i++) {
            TimeRange next = sorted.get(i);
            Instant latestValidStartInCurrent = current.end().minus(durationMinutes, ChronoUnit.MINUTES);
            if (!next.start().isAfter(latestValidStartInCurrent)) {
                Instant maxEnd = next.end().isAfter(current.end()) ? next.end() : current.end();
                current = new TimeRange(current.start(), maxEnd);
            } else {
                result.add(current);
                current = next;
            }
        }
        result.add(current);
        return result;
    }

    /**
     * Snap window edges inward to clean 30-min (or 15-min) boundaries when doing so
     * preserves at least {@code durationMinutes}, keeping every suggested slot allocatable.
     */
    private static TimeRange snapCleanWindow(Instant start, Instant end, int durationMinutes) {
        TimeRange snapped30 = snapInward(start, end, 30, durationMinutes);
        if (snapped30 != null) {
            return snapped30;
        }
        TimeRange snapped15 = snapInward(start, end, 15, durationMinutes);
        if (snapped15 != null) {
            return snapped15;
        }
        return new TimeRange(start, end);
    }

    private static TimeRange snapInward(Instant start, Instant end, int stepMinutes, int durationMinutes) {
        long stepSec = stepMinutes * 60L;
        long startSec = start.getEpochSecond();
        long startRem = Math.floorMod(startSec, stepSec);
        long ceilStartSec = (startRem == 0 && start.getNano() == 0)
                ? startSec
                : startSec + (stepSec - startRem);
        long endSec = end.getEpochSecond();
        long floorEndSec = endSec - Math.floorMod(endSec, stepSec);
        Instant snappedStart = Instant.ofEpochSecond(ceilStartSec);
        Instant snappedEnd = Instant.ofEpochSecond(floorEndSec);
        if (snappedEnd.isAfter(snappedStart)
                && ChronoUnit.MINUTES.between(snappedStart, snappedEnd) >= durationMinutes) {
            return new TimeRange(snappedStart, snappedEnd);
        }
        return null;
    }

    private TechDayProjection projectTechDay(
            LocalDate date,
            LocalDate horizonEnd,
            List<WeeklyScheduleRule> rules,
            List<ScheduleException> dayExceptions,
            List<ScheduleWindow> allWindows,
            List<TimeRange> activeAllocRanges) {
        Instant dayStart = date.atStartOfDay(VN_ZONE).toInstant();
        Instant dayEnd = date.plusDays(1).atStartOfDay(VN_ZONE).toInstant();
        // Include +/-2h around the day so buffer checks near shift edges still see contiguous windows.
        Instant spanStart = dayStart.minus(2, ChronoUnit.HOURS);
        Instant spanEnd = dayEnd.plus(2, ChronoUnit.HOURS);

        boolean hasDayWindows = allWindows.stream()
                .anyMatch(w -> w.getStartsAt().isBefore(dayEnd) && w.getEndsAt().isAfter(dayStart));

        List<TimeRange> workingRanges = new ArrayList<>();
        List<TimeRange> rawAvailable = new ArrayList<>();
        List<TimeRange> blockedRanges = new ArrayList<>(activeAllocRanges);

        if (hasDayWindows) {
            for (ScheduleWindow w : allWindows) {
                if (!w.getStartsAt().isBefore(spanEnd) || !w.getEndsAt().isAfter(spanStart)) {
                    continue;
                }
                if ("BREAK".equalsIgnoreCase(w.getStatus())) {
                    blockedRanges.add(new TimeRange(w.getStartsAt(), w.getEndsAt()));
                } else if (ScheduleReconciliationService.isBooked(w)) {
                    TimeRange tr = new TimeRange(w.getStartsAt(), w.getEndsAt());
                    if (w.getStartsAt().isBefore(dayEnd) && w.getEndsAt().isAfter(dayStart)) {
                        workingRanges.add(tr);
                    }
                    blockedRanges.add(tr);
                } else if ("AVAILABLE".equalsIgnoreCase(w.getStatus())) {
                    TimeRange tr = new TimeRange(w.getStartsAt(), w.getEndsAt());
                    if (w.getStartsAt().isBefore(dayEnd) && w.getEndsAt().isAfter(dayStart)) {
                        workingRanges.add(tr);
                    }
                    rawAvailable.add(tr);
                }
            }
        } else if (date.isAfter(horizonEnd)) {
            ScheduleReconciliationService.EffectiveDayPlan plan =
                    reconciliationService.computeEffectiveDay(date, rules, dayExceptions, VN_ZONE);
            if (!plan.fullDayUnavailable() && !plan.desiredWorkingRanges().isEmpty()) {
                workingRanges.addAll(plan.desiredWorkingRanges());
                rawAvailable.addAll(plan.desiredWorkingRanges());
            }
        }

        List<TimeRange> netFree = IntervalMath.subtract(IntervalMath.merge(rawAvailable), blockedRanges);
        return new TechDayProjection(IntervalMath.merge(workingRanges), netFree);
    }

    private boolean isOfferingCoveredAt(UUID offeringId, String provinceCode, String wardCode) {
        List<ServiceCoverageAreaEntity> areas = coverageAreaRepository
                .findByServiceOfferingIdAndActiveTrueOrderByLevelAscLocationCodeAsc(offeringId);
        return areas.stream().anyMatch(area -> ("WARD".equalsIgnoreCase(area.getLevel())
                && wardCode != null
                && area.getLocationCode().equalsIgnoreCase(wardCode))
                || ("PROVINCE".equalsIgnoreCase(area.getLevel())
                        && provinceCode != null
                        && area.getLocationCode().equalsIgnoreCase(provinceCode)));
    }

    private boolean isProviderActiveAndApproved(ProviderEntity provider) {
        if (provider == null || !"ACTIVE".equalsIgnoreCase(provider.getStatus())) {
            return false;
        }
        if (provider.getOrganizationId() == null) {
            return true;
        }
        return organizationRepository.findById(provider.getOrganizationId())
                .map(OrganizationEntity::getStatus)
                .map(st -> st == OrganizationStatus.APPROVED)
                .orElse(true);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String formatLocalTime(Instant instant, boolean isEndOfDay) {
        if (isEndOfDay && instant.atZone(VN_ZONE).toLocalTime().equals(LocalTime.MIDNIGHT)) {
            return "24:00";
        }
        return instant.atZone(VN_ZONE).toLocalTime().format(HH_MM);
    }

    private record TechDayProjection(
            List<TimeRange> workingRanges,
            List<TimeRange> freeRanges) {
    }
}
