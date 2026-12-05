package com.homecare.household.service;

import static org.assertj.core.api.Assertions.assertThat;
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

import com.homecare.common.event.DomainEventContracts;
import com.homecare.household.client.BookingUsageGrpcClient;
import com.homecare.household.dto.HouseholdDtos.CreateDeviceRequest;
import com.homecare.household.dto.HouseholdDtos.CreateHouseholdRequest;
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
        var device = service.createDevice(owner,
                new CreateDeviceRequest(household.id(), "AC", "AC", "Brand", "Model", null, LocalDate.now()));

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
        var activeDevice = service.createDevice(owner,
                new CreateDeviceRequest(household.id(), "AC", "AC", "Brand", "Model", null, LocalDate.now()));
        var archivedDevice = service.createDevice(owner,
                new CreateDeviceRequest(household.id(), "Old AC", "AC", "Brand", "Model", null, LocalDate.now()));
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
        var device = service.createDevice(owner,
                new CreateDeviceRequest(household.id(), "AC", "AC", "Brand", "Model", null, LocalDate.now()));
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
                new UpdateMaintenanceScheduleRequest(null, null, null, null, false));
        assertThat(muted.reminderEnabled()).isFalse();
    }

    @Test
    void concurrentAcceptanceReplayCreatesOneRecordWithoutAdvancingUnselectedSchedule() throws Exception {
        String owner = "maintenance-" + UUID.randomUUID();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("Home", "Address", null));
        var device = service.createDevice(owner,
                new CreateDeviceRequest(household.id(), "AC", "AC", "Brand", "Model", null, LocalDate.now()));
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

    private Map<String, Object> event(
            String type, UUID booking, UUID device, String owner, String bookingType, String acceptedAt) {
        return Map.of(
                DomainEventContracts.FIELD_EVENT_TYPE, type,
                DomainEventContracts.FIELD_DATA, Map.of(
                        "bookingId", booking, "deviceId", device, "requesterProfileId", owner,
                        "bookingType", bookingType, "serviceName", "Maintenance", "acceptedAt", acceptedAt));
    }
}
