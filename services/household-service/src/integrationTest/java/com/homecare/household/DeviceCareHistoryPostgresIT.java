package com.homecare.household;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.homecare.household.client.BookingUsageGrpcClient;
import com.homecare.household.dto.HouseholdDtos.CreateDeviceRequest;
import com.homecare.household.dto.HouseholdDtos.CreateHouseholdRequest;
import com.homecare.household.dto.HouseholdDtos.CompleteMaintenanceScheduleRequest;
import com.homecare.household.dto.HouseholdDtos.UpdateMaintenanceScheduleRequest;
import com.homecare.household.entity.CareRecord;
import com.homecare.household.entity.MaintenanceSchedule;
import com.homecare.household.repository.CareRecordRepository;
import com.homecare.household.repository.HouseholdOutboxEventRepository;
import com.homecare.household.repository.MaintenancePolicyRepository;
import com.homecare.household.repository.MaintenanceScheduleRepository;
import com.homecare.household.service.HouseholdDomainService;
import com.homecare.household.service.MaintenanceCompletionService;

@SpringBootTest
@Testcontainers
@TestPropertySource(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "homecare.maintenance.poll-ms=3600000",
        "homecare.locations.auto-seed-if-empty=false"
})
class DeviceCareHistoryPostgresIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Autowired HouseholdDomainService service;
    @Autowired MaintenanceCompletionService completionService;
    @Autowired MaintenancePolicyRepository policyRepository;
    @Autowired MaintenanceScheduleRepository scheduleRepository;
    @Autowired CareRecordRepository careRecordRepository;
    @Autowired HouseholdOutboxEventRepository outboxEventRepository;
    @Autowired JdbcTemplate jdbcTemplate;

    @MockitoBean BookingUsageGrpcClient bookingUsageGrpcClient;

    @BeforeEach
    void setup() {
        when(bookingUsageGrpcClient.hasLinkedBookings(any())).thenReturn(false);
    }

    @Test
    void verifiesFlywaySeededPoliciesCheckConstraintsUniqueIndexAndSkipLockedConcurrency() throws Exception {
        // 1. Seeded baseline v0.1 category policies exist
        assertThat(policyRepository.findFirstByCategoryAndModelIsNullAndStatusOrderByPolicyVersionDesc("AIR_CONDITIONER", "APPROVED"))
                .isPresent();
        assertThat(policyRepository.findFirstByCategoryAndModelIsNullAndStatusOrderByPolicyVersionDesc("WATER_HEATER", "APPROVED"))
                .isPresent();

        String owner = "pg-it-" + UUID.randomUUID();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("PG Home", "123 Street", "Asia/Ho_Chi_Minh"));
        var device = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id())
                .name("Điều hòa")
                .deviceType("AIR_CONDITIONER")
                .brand("Daikin")
                .purchaseDate(LocalDate.now())
                .build());
        Instant deviceCreatedAt = jdbcTemplate.queryForObject(
                "SELECT created_at FROM devices WHERE id = ?", Timestamp.class, device.id()).toInstant();
        assertThat(device.createdAt().plusNanos(500).truncatedTo(ChronoUnit.MICROS)).isEqualTo(deviceCreatedAt);
        assertThat(device.updatedAt().plusNanos(500).truncatedTo(ChronoUnit.MICROS)).isEqualTo(
                jdbcTemplate.queryForObject("SELECT updated_at FROM devices WHERE id = ?",
                        Timestamp.class, device.id()).toInstant());
        // Auto-created schedule from seeded category default policy
        assertThat(scheduleRepository.findByDeviceIdOrderByDueOnAsc(device.id())).hasSize(1);

        // 2. DB CHECK constraints reject invalid device status, origin_source, and cadence_months
        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE devices SET status = 'INVALID' WHERE id = ?", device.id()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE devices SET origin_source = 'UNKNOWN' WHERE id = ?", device.id()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE maintenance_schedules SET cadence_months = 0 WHERE device_id = ?", device.id()))
                .isInstanceOf(DataIntegrityViolationException.class);

        // 3. uq_care_record_booking_kind enforces unique (booking_id, kind) while allowing multiple manual (booking_id NULL) records
        UUID bookingId = UUID.randomUUID();
        careRecordRepository.saveAndFlush(CareRecord.builder()
                .id(UUID.randomUUID()).deviceId(device.id()).ownerProfileId(owner).kind("PAID_REPAIR")
                .occurredAt(Instant.now()).title("First").bookingId(bookingId).createdAt(Instant.now()).build());
        assertThatThrownBy(() -> careRecordRepository.saveAndFlush(CareRecord.builder()
                .id(UUID.randomUUID()).deviceId(device.id()).ownerProfileId(owner).kind("PAID_REPAIR")
                .occurredAt(Instant.now()).title("Duplicate").bookingId(bookingId).createdAt(Instant.now()).build()))
                .isInstanceOf(DataIntegrityViolationException.class);

        careRecordRepository.saveAndFlush(CareRecord.builder()
                .id(UUID.randomUUID()).deviceId(device.id()).ownerProfileId(owner).kind("MANUAL")
                .occurredAt(Instant.now()).title("Manual 1").bookingId(null).createdAt(Instant.now()).build());
        careRecordRepository.saveAndFlush(CareRecord.builder()
                .id(UUID.randomUUID()).deviceId(device.id()).ownerProfileId(owner).kind("MANUAL")
                .occurredAt(Instant.now()).title("Manual 2").bookingId(null).createdAt(Instant.now()).build());

        // 4. Concurrent FOR UPDATE SKIP LOCKED reminder worker emits exactly 1 outbox event without rollback
        outboxEventRepository.deleteAll();
        scheduleRepository.deleteAll();
        LocalDate todayVn = LocalDate.now(HouseholdDomainService.VIETNAM_ZONE);
        scheduleRepository.saveAndFlush(MaintenanceSchedule.builder()
                .id(UUID.randomUUID()).deviceId(device.id()).ownerProfileId(owner).title("Due Now")
                .cadenceMonths(6).dueOn(todayVn.plusDays(1)).status("SCHEDULED").reminderEnabled(true)
                .createdAt(Instant.now()).build());
        var overdue = scheduleRepository.saveAndFlush(MaintenanceSchedule.builder()
                .id(UUID.randomUUID()).deviceId(device.id()).ownerProfileId(owner).title("Overdue")
                .cadenceMonths(6).dueOn(todayVn.minusDays(1)).status("SCHEDULED").reminderEnabled(true)
                .createdAt(Instant.now()).build());

        var pool = Executors.newFixedThreadPool(2);
        var startGate = new CountDownLatch(1);
        Future<Integer> f1 = pool.submit(() -> {
            startGate.await();
            return service.enqueueDueMaintenanceReminders(todayVn);
        });
        Future<Integer> f2 = pool.submit(() -> {
            startGate.await();
            return service.enqueueDueMaintenanceReminders(todayVn);
        });
        startGate.countDown();
        int totalEnqueued = f1.get() + f2.get();
        pool.shutdown();

        assertThat(totalEnqueued).isEqualTo(1);
        assertThat(outboxEventRepository.count()).isEqualTo(1);
        assertThat(scheduleRepository.findById(overdue.getId()).orElseThrow().getNotifiedAt()).isNull();
        var archived = service.archiveDevice(owner, device.id());
        assertThat(archived.archivedAt()).isNotNull();
        assertThat(jdbcTemplate.queryForObject("SELECT created_at FROM devices WHERE id = ?",
                Timestamp.class, device.id()).toInstant()).isEqualTo(deviceCreatedAt);
        assertThat(archived.updatedAt().plusNanos(500).truncatedTo(ChronoUnit.MICROS)).isEqualTo(
                jdbcTemplate.queryForObject("SELECT updated_at FROM devices WHERE id = ?",
                        Timestamp.class, device.id()).toInstant());
    }

    @Test
    void bookingAcceptancePromotesSelfReportedCareRecordAndPreservesConfirmationTimestamp() {
        String owner = "pg-promotion-" + UUID.randomUUID();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("Promotion Home", "123 Street", null));
        var device = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id())
                .name("Air conditioner")
                .deviceType("AIR_CONDITIONER")
                .brand("Daikin")
                .purchaseDate(LocalDate.now())
                .build());
        var schedule = scheduleRepository.findByDeviceIdOrderByDueOnAsc(device.id()).getFirst();
        LocalDate occurrenceDueOn = LocalDate.now(HouseholdDomainService.VIETNAM_ZONE).plusDays(2);
        schedule.setDueOn(occurrenceDueOn);
        scheduleRepository.saveAndFlush(schedule);

        UUID bookingId = UUID.randomUUID();
        when(bookingUsageGrpcClient.verifyBookingForCareHistory(bookingId, owner, device.id()))
                .thenReturn(new BookingUsageGrpcClient.CareHistoryBooking(
                        "REQUESTED", null, "MAINTENANCE", "Filter cleaning", "Provider", "AC", "Air conditioning"));
        var request = new CompleteMaintenanceScheduleRequest("SELF_REPORTED", true, bookingId, occurrenceDueOn);
        var selfReported = completionService.complete(owner, schedule.getId(), request);
        Instant selfReportedAt = jdbcTemplate.queryForObject(
                "SELECT self_reported_at FROM care_records WHERE id = ?", Timestamp.class, selfReported.careRecord().id())
                .toInstant();
        assertThat(selfReported.careRecord().source()).isEqualTo("SELF_REPORTED");
        assertThat(selfReported.careRecord().selfReportedAt().plusNanos(500).truncatedTo(ChronoUnit.MICROS))
                .isEqualTo(selfReportedAt.plusNanos(500).truncatedTo(ChronoUnit.MICROS));

        Instant acceptedAt = Instant.parse("2026-12-05T03:00:00Z");
        var promoted = service.recordCareHistoryFromBookingAccepted(
                bookingId, device.id(), owner, "MAINTENANCE", "Filter cleaning", acceptedAt, null);
        var promotedAt = jdbcTemplate.queryForObject(
                "SELECT self_reported_at FROM care_records WHERE id = ?", Timestamp.class, selfReported.careRecord().id())
                .toInstant();

        assertThat(promoted.id()).isEqualTo(selfReported.careRecord().id());
        assertThat(promoted.source()).isEqualTo("BOOKING_VERIFIED");
        assertThat(promoted.occurredAt()).isEqualTo(acceptedAt);
        assertThat(promoted.scheduleOccurrenceDueOn()).isEqualTo(occurrenceDueOn);
        assertThat(promoted.selfReportedAt().plusNanos(500).truncatedTo(ChronoUnit.MICROS))
                .isEqualTo(selfReportedAt.plusNanos(500).truncatedTo(ChronoUnit.MICROS));
        assertThat(promotedAt).isEqualTo(selfReportedAt);
        assertThat(scheduleRepository.findById(schedule.getId()).orElseThrow().getDueOn())
                .isEqualTo(acceptedAt.atZone(HouseholdDomainService.VIETNAM_ZONE).toLocalDate().plusMonths(6));

        service.recordCareHistoryFromBookingAccepted(
                bookingId, device.id(), owner, "MAINTENANCE", "Filter cleaning", acceptedAt, null);
        assertThat(careRecordRepository.findByBookingIdAndKind(bookingId, "MAINTENANCE")).hasValueSatisfying(record ->
                assertThat(record.getId()).isEqualTo(selfReported.careRecord().id()));
        assertThat(scheduleRepository.findById(schedule.getId()).orElseThrow().getDueOn())
                .isEqualTo(acceptedAt.atZone(HouseholdDomainService.VIETNAM_ZONE).toLocalDate().plusMonths(6));
    }

    @Test
    void concurrentSelfReportAndBookingAcceptanceKeepOneRecordAndOneOccurrenceAdvance() throws Exception {
        String owner = "pg-concurrent-promotion-" + UUID.randomUUID();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("Concurrent Home", "123 Street", null));
        var device = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id())
                .name("Air conditioner")
                .deviceType("AIR_CONDITIONER")
                .brand("Daikin")
                .purchaseDate(LocalDate.now())
                .build());
        var schedule = scheduleRepository.findByDeviceIdOrderByDueOnAsc(device.id()).getFirst();
        LocalDate occurrenceDueOn = LocalDate.now(HouseholdDomainService.VIETNAM_ZONE).plusDays(2);
        schedule.setDueOn(occurrenceDueOn);
        scheduleRepository.saveAndFlush(schedule);

        UUID bookingId = UUID.randomUUID();
        when(bookingUsageGrpcClient.verifyBookingForCareHistory(bookingId, owner, device.id()))
                .thenReturn(new BookingUsageGrpcClient.CareHistoryBooking(
                        "REQUESTED", null, "MAINTENANCE", "Filter cleaning", "Provider", "AC", "Air conditioning"));
        Instant acceptedAt = Instant.parse("2026-12-05T03:00:00Z");
        var request = new CompleteMaintenanceScheduleRequest("SELF_REPORTED", true, bookingId, occurrenceDueOn);
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        Future<?> customerCompletion = pool.submit(() -> {
            ready.countDown();
            start.await();
            completionService.complete(owner, schedule.getId(), request);
            return null;
        });
        Future<?> acceptedEvent = pool.submit(() -> {
            ready.countDown();
            start.await();
            service.recordCareHistoryFromBookingAccepted(
                    bookingId, device.id(), owner, "MAINTENANCE", "Filter cleaning", acceptedAt, null);
            return null;
        });
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        try {
            customerCompletion.get(15, TimeUnit.SECONDS);
            acceptedEvent.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        var record = careRecordRepository.findByBookingIdAndKind(bookingId, "MAINTENANCE").orElseThrow();
        assertThat(record.getSource()).isEqualTo("BOOKING_VERIFIED");
        assertThat(record.getMaintenanceScheduleId()).isEqualTo(schedule.getId());
        assertThat(record.getScheduleOccurrenceDueOn()).isEqualTo(occurrenceDueOn);
        assertThat(record.getSelfReportedAt()).isNotNull();
        assertThat(careRecordRepository.findByDeviceIdOrderByOccurredAtDesc(device.id())).hasSize(1);
        assertThat(scheduleRepository.findById(schedule.getId()).orElseThrow().getDueOn())
                .isEqualTo(acceptedAt.atZone(HouseholdDomainService.VIETNAM_ZONE).toLocalDate().plusMonths(6));
    }

    @Test
    void promotionPreservesNextScheduleAfterEditSkipOrReminder() {
        PromotionFixture edited = createSelfReportedPromotionFixture("edited");
        PromotionFixture skipped = createSelfReportedPromotionFixture("skipped");
        PromotionFixture reminded = createSelfReportedPromotionFixture("reminded");

        LocalDate editedDueOn = edited.nextDueOn().plusDays(10);
        service.updateSchedule(edited.owner(), edited.scheduleId(),
                UpdateMaintenanceScheduleRequest.builder().dueOn(editedDueOn).build());

        var skippedSchedule = service.skipSchedule(skipped.owner(), skipped.scheduleId());
        Instant skippedAt = scheduleRepository.findById(skipped.scheduleId()).orElseThrow().getLastSkippedAt();

        assertThat(service.enqueueDueMaintenanceReminders(reminded.nextDueOn().minusDays(1))).isGreaterThan(0);
        Instant notifiedAt = scheduleRepository.findById(reminded.scheduleId()).orElseThrow().getNotifiedAt();
        assertThat(notifiedAt).isNotNull();

        Instant acceptedAt = Instant.now().plusSeconds(3 * 24 * 60 * 60);
        for (PromotionFixture fixture : List.of(edited, skipped, reminded)) {
            var promoted = service.recordCareHistoryFromBookingAccepted(
                    fixture.bookingId(), fixture.deviceId(), fixture.owner(), "MAINTENANCE",
                    "Filter cleaning", acceptedAt, null);
            assertThat(promoted.id()).isEqualTo(fixture.careRecordId());
            assertThat(promoted.source()).isEqualTo("BOOKING_VERIFIED");
        }

        assertThat(scheduleRepository.findById(edited.scheduleId()).orElseThrow().getDueOn()).isEqualTo(editedDueOn);
        assertThat(scheduleRepository.findById(skipped.scheduleId()).orElseThrow().getDueOn())
                .isEqualTo(skippedSchedule.dueOn());
        assertThat(scheduleRepository.findById(skipped.scheduleId()).orElseThrow().getLastSkippedAt())
                .isEqualTo(skippedAt);
        assertThat(scheduleRepository.findById(reminded.scheduleId()).orElseThrow().getDueOn())
                .isEqualTo(reminded.nextDueOn());
        assertThat(scheduleRepository.findById(reminded.scheduleId()).orElseThrow().getNotifiedAt())
                .isEqualTo(notifiedAt);
    }

    @Test
    void completionDoesNotMutateScheduleWhenBookingVerificationRejectsOwnerOrDevice() {
        String owner = "pg-invalid-booking-" + UUID.randomUUID();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("Secure Home", "123 Street", null));
        var device = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id())
                .name("Air conditioner")
                .deviceType("AIR_CONDITIONER")
                .brand("Daikin")
                .purchaseDate(LocalDate.now())
                .build());
        var schedule = scheduleRepository.findByDeviceIdOrderByDueOnAsc(device.id()).getFirst();
        UUID wrongOwnerBooking = UUID.randomUUID();
        UUID wrongDeviceBooking = UUID.randomUUID();
        when(bookingUsageGrpcClient.verifyBookingForCareHistory(wrongOwnerBooking, owner, device.id()))
                .thenThrow(new com.homecare.common.error.DomainException(
                        com.homecare.common.error.CommonErrorCode.RESOURCE_NOT_FOUND, "Booking unavailable"));
        when(bookingUsageGrpcClient.verifyBookingForCareHistory(wrongDeviceBooking, owner, device.id()))
                .thenThrow(new com.homecare.common.error.DomainException(
                        com.homecare.common.error.CommonErrorCode.RESOURCE_NOT_FOUND, "Booking unavailable"));
        LocalDate originalDueOn = schedule.getDueOn();

        for (UUID bookingId : new UUID[] {wrongOwnerBooking, wrongDeviceBooking}) {
            assertThatThrownBy(() -> completionService.complete(owner, schedule.getId(),
                    new CompleteMaintenanceScheduleRequest("SELF_REPORTED", true, bookingId, originalDueOn)))
                    .isInstanceOf(com.homecare.common.error.DomainException.class);
        }

        assertThat(careRecordRepository.findByDeviceIdOrderByOccurredAtDesc(device.id())).isEmpty();
        assertThat(scheduleRepository.findById(schedule.getId()).orElseThrow().getDueOn()).isEqualTo(originalDueOn);
    }

    private PromotionFixture createSelfReportedPromotionFixture(String label) {
        String owner = "pg-promotion-" + label + "-" + UUID.randomUUID();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("Promotion Home", "123 Street", null));
        var device = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id())
                .name("Air conditioner")
                .deviceType("AIR_CONDITIONER")
                .brand("Daikin")
                .purchaseDate(LocalDate.now())
                .build());
        var schedule = scheduleRepository.findByDeviceIdOrderByDueOnAsc(device.id()).getFirst();
        LocalDate occurrenceDueOn = LocalDate.now(HouseholdDomainService.VIETNAM_ZONE).plusDays(2);
        schedule.setDueOn(occurrenceDueOn);
        scheduleRepository.saveAndFlush(schedule);

        UUID bookingId = UUID.randomUUID();
        when(bookingUsageGrpcClient.verifyBookingForCareHistory(bookingId, owner, device.id()))
                .thenReturn(new BookingUsageGrpcClient.CareHistoryBooking(
                        "REQUESTED", null, "MAINTENANCE", "Filter cleaning", "Provider", "AC", "Air conditioning"));
        var completion = completionService.complete(owner, schedule.getId(),
                new CompleteMaintenanceScheduleRequest("SELF_REPORTED", true, bookingId, occurrenceDueOn));
        return new PromotionFixture(owner, bookingId, device.id(), schedule.getId(),
                completion.careRecord().id(), completion.schedule().dueOn());
    }

    private record PromotionFixture(
            String owner,
            UUID bookingId,
            UUID deviceId,
            UUID scheduleId,
            UUID careRecordId,
            LocalDate nextDueOn) {}
}
