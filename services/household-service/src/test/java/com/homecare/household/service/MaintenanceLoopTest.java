package com.homecare.household.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.household.client.BookingUsageGrpcClient;
import com.homecare.household.dto.HouseholdDtos.CompleteMaintenanceScheduleRequest;
import com.homecare.household.dto.HouseholdDtos.CreateDeviceRequest;
import com.homecare.household.dto.HouseholdDtos.CreateHouseholdRequest;
import com.homecare.household.dto.HouseholdDtos.CreateMaintenanceScheduleRequest;
import com.homecare.household.dto.HouseholdDtos.UpdateMaintenanceScheduleRequest;
import com.homecare.household.entity.MaintenancePolicyEntity;
import com.homecare.household.entity.MaintenanceSchedule;
import com.homecare.household.repository.CareRecordRepository;
import com.homecare.household.repository.HouseholdOutboxEventRepository;
import com.homecare.household.repository.MaintenancePolicyRepository;
import com.homecare.household.repository.MaintenanceScheduleRepository;

import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@ActiveProfiles("test")
class MaintenanceLoopTest {
    @Autowired HouseholdDomainService service;
    @Autowired MaintenanceCompletionService completionService;
    @Autowired HouseholdEventConsumer eventConsumer;
    @Autowired MaintenancePolicyRepository policies;
    @Autowired MaintenanceScheduleRepository schedules;
    @Autowired CareRecordRepository careRecords;
    @Autowired HouseholdOutboxEventRepository outbox;
    @Autowired ObjectMapper mapper;

    @MockitoBean RabbitTemplate rabbitTemplate;
    @MockitoBean BookingUsageGrpcClient bookingUsageGrpcClient;

    @BeforeEach
    void resetState() {
        schedules.deleteAll();
        outbox.deleteAll();
        policies.deleteAll();
        when(bookingUsageGrpcClient.hasLinkedBookings(any())).thenReturn(false);
    }

    @Test
    void onlyApprovedPolicyCreatesScheduleAndFallsBackToCategoryDefault() {
        String owner = "maintenance-" + UUID.randomUUID();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("Home", "Address", null));
        var device = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id()).name("AC").deviceType("AC").brand("Brand").model("Model")
                .purchaseDate(LocalDate.now()).build());

        assertThat(service.createScheduleFromApprovedPolicy(device.id())).isNull();
        policies.save(MaintenancePolicyEntity.builder()
                .id(UUID.randomUUID()).category("AC").model(null).title("Draft Filter")
                .cadenceMonths(6).policyVersion(1).status("DRAFT").consentGranted(true)
                .createdAt(Instant.now()).updatedAt(Instant.now()).build());
        assertThat(service.createScheduleFromApprovedPolicy(device.id())).isNull();

        policies.save(MaintenancePolicyEntity.builder()
                .id(UUID.randomUUID()).category("AC").model(null).title("Default AC Filter")
                .cadenceMonths(6).policyVersion(2).status("APPROVED").consentGranted(true)
                .createdAt(Instant.now()).updatedAt(Instant.now()).build());

        assertThat(service.createScheduleFromApprovedPolicy(device.id())).isNotNull();
        assertThat(schedules.findByDeviceIdOrderByDueOnAsc(device.id())).hasSize(1);
        // Idempotent replay
        assertThat(service.createScheduleFromApprovedPolicy(device.id())).isNotNull();
        assertThat(schedules.findByDeviceIdOrderByDueOnAsc(device.id())).hasSize(1);
    }

    @Test
    void reminderReplayIsIdempotentSkipsPausedAndArchivedDevicesAndNeverCreatesBooking() {
        String owner = "maintenance-" + UUID.randomUUID();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("Home", "Address", null));
        var activeDevice = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id()).name("AC").deviceType("AC").brand("Brand").model("Model")
                .purchaseDate(LocalDate.now()).build());
        var archivedDevice = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id()).name("Old AC").deviceType("AC").brand("Brand").model("Model")
                .purchaseDate(LocalDate.now()).build());
        service.archiveDevice(owner, archivedDevice.id());

        LocalDate todayVn = LocalDate.now(HouseholdDomainService.VIETNAM_ZONE);
        var activeSchedule = schedules.save(MaintenanceSchedule.builder().id(UUID.randomUUID()).deviceId(activeDevice.id())
                .ownerProfileId(owner).title("Filter").cadenceMonths(6).dueOn(todayVn.plusDays(1))
                .status("SCHEDULED").reminderEnabled(true).createdAt(Instant.now()).build());
        var defaultLeadSchedule = schedules.save(MaintenanceSchedule.builder().id(UUID.randomUUID()).deviceId(activeDevice.id())
                .ownerProfileId(owner).title("Default lead").cadenceMonths(6).dueOn(todayVn.plusDays(6))
                .status("SCHEDULED").reminderEnabled(true).createdAt(Instant.now()).build());
        var oneDayLeadSchedule = schedules.save(MaintenanceSchedule.builder().id(UUID.randomUUID()).deviceId(activeDevice.id())
                .ownerProfileId(owner).title("One day lead").cadenceMonths(6).dueOn(todayVn.plusDays(2))
                .status("SCHEDULED").reminderEnabled(true).reminderLeadTimeDays((short) 1)
                .createdAt(Instant.now()).build());
        var overdueSchedule = schedules.save(MaintenanceSchedule.builder().id(UUID.randomUUID()).deviceId(activeDevice.id())
                .ownerProfileId(owner).title("Overdue").cadenceMonths(6).dueOn(todayVn.minusDays(1))
                .status("SCHEDULED").reminderEnabled(true).createdAt(Instant.now()).build());
        var dueTodaySchedule = schedules.save(MaintenanceSchedule.builder().id(UUID.randomUUID()).deviceId(activeDevice.id())
                .ownerProfileId(owner).title("Due today").cadenceMonths(6).dueOn(todayVn)
                .status("SCHEDULED").reminderEnabled(true).createdAt(Instant.now()).build());
        // Disabled reminder consent must be skipped
        schedules.save(MaintenanceSchedule.builder().id(UUID.randomUUID()).deviceId(activeDevice.id())
                .ownerProfileId(owner).title("Muted").cadenceMonths(6).dueOn(todayVn.minusDays(1))
                .status("SCHEDULED").reminderEnabled(false).createdAt(Instant.now()).build());
        // Archived device schedule must be skipped
        schedules.save(MaintenanceSchedule.builder().id(UUID.randomUUID()).deviceId(archivedDevice.id())
                .ownerProfileId(owner).title("Archived").cadenceMonths(6).dueOn(todayVn.minusDays(1))
                .status("SCHEDULED").reminderEnabled(true).createdAt(Instant.now()).build());

        assertThat(service.enqueueDueMaintenanceReminders(todayVn)).isEqualTo(2);
        assertThat(service.enqueueDueMaintenanceReminders(todayVn)).isZero();
        var events = outbox.findAll();
        assertThat(events).hasSize(2);
        assertThat(events.getFirst().getEventType()).isEqualTo(DomainEventContracts.MAINTENANCE_REMINDER_DUE);
        assertThat(events.getFirst().getRoutingKey()).isEqualTo(DomainEventContracts.MAINTENANCE_REMINDER_DUE);
        assertThat(schedules.findById(activeSchedule.getId()).orElseThrow().getNotifiedAt()).isNotNull();
        assertThat(schedules.findById(defaultLeadSchedule.getId()).orElseThrow().getNotifiedAt()).isNotNull();
        assertThat(schedules.findById(oneDayLeadSchedule.getId()).orElseThrow().getNotifiedAt()).isNull();
        assertThat(schedules.findById(overdueSchedule.getId()).orElseThrow().getNotifiedAt()).isNull();
        assertThat(schedules.findById(dueTodaySchedule.getId()).orElseThrow().getNotifiedAt()).isNull();
        assertThat(service.enqueueDueMaintenanceReminders(todayVn.plusDays(1))).isEqualTo(1);
        assertThat(service.enqueueDueMaintenanceReminders(todayVn.plusDays(1))).isZero();
        assertThat(outbox.findAll()).hasSize(3);
        assertThat(schedules.findById(oneDayLeadSchedule.getId()).orElseThrow().getNotifiedAt()).isNotNull();
    }

    @Test
    void acceptedMaintenanceHistoryDoesNotAdvanceAnUnselectedScheduleAndSkipCreatesZeroCareRecords() throws Exception {
        String owner = "maintenance-" + UUID.randomUUID();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("Home", "Address", null));
        var device = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id()).name("AC").deviceType("AC").brand("Brand").model("Model")
                .purchaseDate(LocalDate.now()).build());
        LocalDate due = LocalDate.now(HouseholdDomainService.VIETNAM_ZONE).minusDays(2);
        var schedule = schedules.save(MaintenanceSchedule.builder().id(UUID.randomUUID()).deviceId(device.id())
                .ownerProfileId(owner).title("Filter").cadenceMonths(6).dueOn(due).status("SCHEDULED")
                .reminderEnabled(true).createdAt(Instant.now()).build());

        // D-11.5: BOOKING_COMPLETED does NOT create CareRecord or advance schedule
        UUID booking = UUID.randomUUID();
        eventConsumer.onDomainEvent(mapper.writeValueAsString(event(DomainEventContracts.BOOKING_COMPLETED,
                booking, device.id(), owner, "MAINTENANCE", "2026-11-24T18:30:00Z")));
        assertThat(careRecords.findByDeviceIdOrderByOccurredAtDesc(device.id())).isEmpty();
        assertThat(schedules.findById(schedule.getId()).orElseThrow().getDueOn()).isEqualTo(due);

        // Accepted history must not choose and advance an arbitrary schedule for the Device.
        eventConsumer.onDomainEvent(mapper.writeValueAsString(event(DomainEventContracts.BOOKING_ACCEPTED,
                booking, device.id(), owner, "MAINTENANCE", "2026-11-24T18:30:00Z")));
        eventConsumer.onDomainEvent(mapper.writeValueAsString(event(DomainEventContracts.BOOKING_ACCEPTED,
                booking, device.id(), owner, "MAINTENANCE", "2026-11-24T18:30:00Z")));

        assertThat(careRecords.findByDeviceIdOrderByOccurredAtDesc(device.id())).hasSize(1);
        var unchangedSchedule = schedules.findById(schedule.getId()).orElseThrow();
        assertThat(unchangedSchedule.getDueOn()).isEqualTo(due);
        assertThat(unchangedSchedule.getLastServicedAt()).isNull();
        assertThat(unchangedSchedule.getCompletedAt()).isNull();

        // D-31: SKIP advances dueOn = today(VN) + cadenceMonths and creates ZERO CareRecords
        var skipped = service.skipSchedule(owner, schedule.getId());
        assertThat(skipped.dueOn()).isEqualTo(LocalDate.now(HouseholdDomainService.VIETNAM_ZONE).plusMonths(6));
        assertThat(skipped.lastSkippedAt()).isNotNull();
        assertThat(careRecords.findByDeviceIdOrderByOccurredAtDesc(device.id())).hasSize(1);

        // Toggle reminderEnabled off
        var muted = service.updateSchedule(owner, schedule.getId(),
                UpdateMaintenanceScheduleRequest.builder().reminderEnabled(false).build());
        assertThat(muted.reminderEnabled()).isFalse();
    }

    @Test
    void concurrentAcceptanceReplayCreatesOneRecordWithoutAdvancingUnselectedSchedule() throws Exception {
        String owner = "maintenance-" + UUID.randomUUID();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("Home", "Address", null));
        var device = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id()).name("AC").deviceType("AC").brand("Brand").model("Model")
                .purchaseDate(LocalDate.now()).build());
        LocalDate due = LocalDate.now(HouseholdDomainService.VIETNAM_ZONE).minusDays(1);
        var schedule = schedules.save(MaintenanceSchedule.builder().id(UUID.randomUUID()).deviceId(device.id())
                .ownerProfileId(owner).title("Filter").cadenceMonths(6).dueOn(due).status("SCHEDULED")
                .reminderEnabled(true).createdAt(Instant.now()).build());
        UUID booking = UUID.randomUUID();
        String payload = mapper.writeValueAsString(event(DomainEventContracts.BOOKING_ACCEPTED,
                booking, device.id(), owner, "MAINTENANCE", "2026-11-24T18:30:00Z"));
        AtomicReference<Throwable> deliveryFailure = new AtomicReference<>();
        Runnable replay = () -> {
            try {
                eventConsumer.onDomainEvent(payload);
            } catch (Throwable failure) {
                deliveryFailure.compareAndSet(null, failure);
            }
        };
        var first = new Thread(replay);
        var second = new Thread(replay);
        first.start();
        second.start();
        first.join();
        second.join();

        assertThat(deliveryFailure.get()).isNull();
        assertThat(careRecords.findByDeviceIdOrderByOccurredAtDesc(device.id())).hasSize(1);
        var unchangedSchedule = schedules.findById(schedule.getId()).orElseThrow();
        assertThat(unchangedSchedule.getDueOn()).isEqualTo(due);
        assertThat(unchangedSchedule.getLastServicedAt()).isNull();
        assertThat(unchangedSchedule.getCompletedAt()).isNull();
    }

    @Test
    void validatesReminderLeadTimeBoundsPauseResumeMonthEndLeapYearAndBookingVerifiedReuse() {
        String owner = "maint-edge-" + UUID.randomUUID();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("Home", "Address", null));
        var device = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id()).name("AC").deviceType("AC").brand("Daikin").model("FTKC")
                .purchaseDate(LocalDate.now()).build());

        // Invalid lead time bounds (must be 1..365) must reject explicitly
        assertThatThrownBy(() -> service.createSchedule(owner, device.id(),
                new CreateMaintenanceScheduleRequest("Check 0", 6, LocalDate.of(2026, 6, 15), true, 0)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");
        assertThatThrownBy(() -> service.createSchedule(owner, device.id(),
                new CreateMaintenanceScheduleRequest("Check 366", 6, LocalDate.of(2026, 6, 15), true, 366)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");

        // Default lead time is 7 days
        var defaultSchedule = service.createSchedule(owner, device.id(),
                new CreateMaintenanceScheduleRequest("Default Lead", 1, LocalDate.of(2024, 3, 1)));
        assertThat(defaultSchedule.reminderLeadTimeDays()).isEqualTo((short) 7);

        // Pause excludes from due reminders; Resume restores eligibility
        var paused = service.updateSchedule(owner, defaultSchedule.id(),
                UpdateMaintenanceScheduleRequest.builder().status("PAUSED").build());
        assertThat(paused.status()).isEqualTo("PAUSED");
        assertThat(service.enqueueDueMaintenanceReminders(LocalDate.of(2024, 2, 25))).isZero();
        var resumed = service.updateSchedule(owner, defaultSchedule.id(),
                UpdateMaintenanceScheduleRequest.builder().status("SCHEDULED").build());
        assertThat(resumed.status()).isEqualTo("SCHEDULED");
        assertThat(service.enqueueDueMaintenanceReminders(LocalDate.of(2024, 2, 25))).isEqualTo(1);

        // Month-end / leap-year recurrence on BOOKING_VERIFIED completion reusing accepted CareRecord
        var leapSchedule = schedules.saveAndFlush(MaintenanceSchedule.builder()
                .id(UUID.randomUUID()).deviceId(device.id()).ownerProfileId(owner)
                .title("Month-end Leap").cadenceMonths(1).dueOn(LocalDate.of(2024, 1, 31))
                .status("SCHEDULED").reminderEnabled(true).reminderLeadTimeDays((short) 7)
                .createdAt(Instant.now()).build());
        UUID acceptedBookingId = UUID.randomUUID();
        Instant jan31AcceptedAt = Instant.parse("2024-01-31T03:00:00Z"); // 2024-01-31 in Asia/Ho_Chi_Minh
        var createdVerified = service.recordCareHistoryFromBookingAccepted(
                acceptedBookingId, device.id(), owner, "MAINTENANCE", "Bảo dưỡng tháng 1", jan31AcceptedAt, null);
        when(bookingUsageGrpcClient.verifyBookingForCareHistory(acceptedBookingId, owner, device.id()))
                .thenReturn(new BookingUsageGrpcClient.CareHistoryBooking(
                        "ACCEPTED", jan31AcceptedAt, "MAINTENANCE", "Bảo dưỡng tháng 1", "Provider A", "AC", "Máy lạnh"));

        var completed = completionService.complete(owner, leapSchedule.getId(),
                new CompleteMaintenanceScheduleRequest("BOOKING_VERIFIED", false, acceptedBookingId, LocalDate.of(2024, 1, 31)));
        assertThat(completed.careRecord().id()).isEqualTo(createdVerified.id());
        assertThat(completed.careRecord().source()).isEqualTo("BOOKING_VERIFIED");
        assertThat(completed.schedule().dueOn()).isEqualTo(LocalDate.of(2024, 2, 29));
        assertThat(careRecords.findByDeviceIdOrderByOccurredAtDesc(device.id())).hasSize(1);

        // Next 12-month cadence from leap day 2024-02-29 lands on 2025-02-28
        service.updateSchedule(owner, leapSchedule.getId(),
                UpdateMaintenanceScheduleRequest.builder().cadenceMonths(12).build());
        UUID feb29BookingId = UUID.randomUUID();
        Instant feb29AcceptedAt = Instant.parse("2024-02-29T03:00:00Z");
        service.recordCareHistoryFromBookingAccepted(
                feb29BookingId, device.id(), owner, "MAINTENANCE", "Bảo dưỡng năm nhuận", feb29AcceptedAt, null);
        when(bookingUsageGrpcClient.verifyBookingForCareHistory(feb29BookingId, owner, device.id()))
                .thenReturn(new BookingUsageGrpcClient.CareHistoryBooking(
                        "ACCEPTED", feb29AcceptedAt, "MAINTENANCE", "Bảo dưỡng năm nhuận", "Provider A", "AC", "Máy lạnh"));
        var leapToNonLeap = completionService.complete(owner, leapSchedule.getId(),
                new CompleteMaintenanceScheduleRequest("BOOKING_VERIFIED", false, feb29BookingId, LocalDate.of(2024, 2, 29)));
        assertThat(leapToNonLeap.schedule().dueOn()).isEqualTo(LocalDate.of(2025, 2, 28));
    }

    private Map<String, Object> event(
            String type, UUID booking, UUID device, String owner, String bookingType, String acceptedAt) {
        return Map.of(
                DomainEventContracts.FIELD_EVENT_TYPE, type,
                DomainEventContracts.FIELD_DATA, Map.of(
                        "bookingId", booking, "deviceId", device, "requesterProfileId", owner,
                        "bookingType", bookingType, "serviceName", "Maintenance", "acceptedAt", acceptedAt));
    }
}
