package com.homecare.household.service;

import com.homecare.household.repository.HouseholdOutboxEventRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.OrgRolePermissionMapper;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.security.VerifiedMembership;
import com.homecare.common.web.EtagSupport;
import com.homecare.household.client.BookingUsageGrpcClient;
import com.homecare.household.client.ProviderOrgClient;
import com.homecare.household.dto.HouseholdDtos.CareRecordResponse;
import com.homecare.household.dto.HouseholdDtos.CreateCareRecordRequest;
import com.homecare.household.dto.HouseholdDtos.CreateDeviceRequest;
import com.homecare.household.dto.HouseholdDtos.CreateHouseholdRequest;
import com.homecare.household.dto.HouseholdDtos.CreateMaintenancePolicyRequest;
import com.homecare.household.dto.HouseholdDtos.CreateMaintenanceScheduleRequest;
import com.homecare.household.dto.HouseholdDtos.CreateWarrantyRequest;
import com.homecare.household.dto.HouseholdDtos.DeviceRemovalResponse;
import com.homecare.household.dto.HouseholdDtos.DeviceResponse;
import com.homecare.household.dto.HouseholdDtos.HouseholdResponse;
import com.homecare.household.dto.HouseholdDtos.MaintenanceScheduleResponse;
import com.homecare.household.dto.HouseholdDtos.UpdateCareRecordRequest;
import com.homecare.household.dto.HouseholdDtos.UpdateDeviceRequest;
import com.homecare.household.dto.HouseholdDtos.UpdateMaintenanceScheduleRequest;
import com.homecare.household.dto.HouseholdDtos.UpdateWarrantyRequest;
import com.homecare.household.dto.HouseholdDtos.VerifyDeviceReferenceResponse;
import com.homecare.household.dto.HouseholdDtos.VerifyWarrantyResponse;
import com.homecare.household.dto.HouseholdDtos.WarrantyResponse;
import com.homecare.household.entity.HouseholdOutboxEvent;
import com.homecare.household.entity.Warranty;
import com.homecare.household.repository.DeviceRepository;
import com.homecare.household.repository.MaintenanceScheduleRepository;
import com.homecare.household.repository.WarrantyRepository;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.interceptor.TransactionAttributeSource;
import org.springframework.web.context.WebApplicationContext;
import com.homecare.household.dto.HouseholdDtos;

@SpringBootTest
@ActiveProfiles("test")
class HouseholdDomainServiceTest {
    @Autowired WebApplicationContext webContext;
    @Autowired WarrantyRepository warranties;
    @Autowired MaintenanceScheduleRepository schedules;
    @Autowired DeviceRepository devices;

    @Test
    void ownerNameEntryHasWriteTransactionOnServiceProxy() throws Exception {
        var source = webContext.getBean(TransactionAttributeSource.class);
        var method = HouseholdDomainService.class.getMethod("createWarranty", String.class, String.class,
                UUID.class, CreateWarrantyRequest.class);
        assertThat(AopUtils.isAopProxy(service)).isTrue();
        var tx = source.getTransactionAttribute(method, HouseholdDomainService.class);
        assertThat(tx).isNotNull();
        assertThat(tx.isReadOnly()).isFalse();
    }

    @Test
    void customerListsAndHouseholdDeleteAreOwnerScopedAndCascade() throws Exception {
        String owner = UUID.randomUUID().toString();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("Home", "Address", null));
        var device = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id())
                .name("AC")
                .deviceType("AC")
                .brand("Brand")
                .model("Model")
                .purchaseDate(LocalDate.now())
                .build());
        var warranty = service.createWarranty(owner, device.id(), CreateWarrantyRequest.builder()
                .providerName("Vendor")
                .startsOn(LocalDate.now())
                .endsOn(LocalDate.now().plusYears(1))
                .build());
        service.createSchedule(owner, device.id(), new CreateMaintenanceScheduleRequest("Maintenance", 1, LocalDate.now().plusDays(1)));
        var mvc = MockMvcBuilders.webAppContextSetup(webContext)
                .apply(SecurityMockMvcConfigurers.springSecurity()).build();
        var auth = SecurityMockMvcRequestPostProcessors.jwt().jwt(j -> j.subject(owner));
        for (String path : List.of("/api/v1/warranties", "/api/v1/maintenance-schedules")) {
            mvc.perform(MockMvcRequestBuilders.get(path).with(auth))
                    .andExpect(MockMvcResultMatchers.status().isOk())
                    .andExpect(MockMvcResultMatchers.jsonPath("$.data.items.length()").value(1));
        }
        assertThatThrownBy(() -> service.deleteHousehold("outsider", household.id())).isInstanceOf(DomainException.class);
        // D-28: Household with a device that has warranty history cannot be hard-deleted.
        assertThatThrownBy(() -> service.deleteHousehold(owner, household.id()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("OPERATION_FORBIDDEN");

        // Removing warranty frees the manual device for clean hard-delete and household cascade.
        service.deleteWarranty(owner, warranty.id());
        service.deleteHousehold(owner, household.id());
        assertThat(devices.findById(device.id())).isEmpty();
        assertThat(warranties.findById(warranty.id())).isEmpty();
        assertThat(schedules.findByDeviceIdOrderByDueOnAsc(device.id())).isEmpty();
    }

    @Test
    void createScheduleIdempotencyReplaysSamePayloadAndRejectsDifferentPayload() {
        String owner = "idem-owner-" + UUID.randomUUID();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("Home", "Address", null));
        var device = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id())
                .name("AC")
                .deviceType("AIR_CONDITIONER")
                .brand("Daikin")
                .model("FTKB25")
                .purchaseDate(LocalDate.now())
                .build());
        LocalDate due = LocalDate.now().plusDays(30);
        var req = new CreateMaintenanceScheduleRequest("Vệ sinh định kỳ", 3, due, true, 7);

        var first = service.createSchedule(owner, device.id(), req, "ai-maint-key-1");
        var replay = service.createSchedule(owner, device.id(), req, "ai-maint-key-1");
        assertThat(replay.id()).isEqualTo(first.id());
        assertThat(schedules.findByDeviceIdOrderByDueOnAsc(device.id())).hasSize(1);

        var different = new CreateMaintenanceScheduleRequest("Thay gas", 6, due, true, 7);
        assertThatThrownBy(() -> service.createSchedule(owner, device.id(), different, "ai-maint-key-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("IDEMPOTENCY_KEY_REUSED");

        // Concurrent same-key/same-payload submissions must create exactly one row
        String concurrentKey = "ai-maint-concurrent-" + UUID.randomUUID();
        var concurrentReq = new CreateMaintenanceScheduleRequest("Kiểm tra gas", 6, due.plusDays(10), true, 7);
        int threads = 4;
        var startGate = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<MaintenanceScheduleResponse>>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    startGate.await();
                    return service.createSchedule(owner, device.id(), concurrentReq, concurrentKey);
                }));
            }
            startGate.countDown();
            var ids = new java.util.HashSet<UUID>();
            for (var f : futures) {
                ids.add(f.get(10, java.util.concurrent.TimeUnit.SECONDS).id());
            }
            assertThat(ids).hasSize(1);
            assertThat(schedules.findByDeviceIdOrderByDueOnAsc(device.id())).hasSize(2);
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            pool.shutdownNow();
        }
    }

    @Autowired
    private HouseholdDomainService service;

    @Autowired
    private HouseholdEventConsumer eventConsumer;

    @Autowired
    private HouseholdOutboxEventRepository outboxEventRepository;

    @MockitoBean
    private ProviderOrgClient providerOrgClient;

    @MockitoBean
    private BookingUsageGrpcClient bookingUsageGrpcClient;

    @BeforeEach
    void setupBookingUsageDefault() {
        when(bookingUsageGrpcClient.hasLinkedBookings(any())).thenReturn(false);
    }

    @Test
    void enforcesOwnershipEtagWarrantyDateOrderScheduleNotificationConflictAndOutbox() {
        String ownerA = "kc-user-customer-a";
        String ownerB = "kc-user-customer-b";

        HouseholdResponse household = service.createHousehold(
                ownerA,
                new CreateHouseholdRequest("Nhà Quận 7", "12 Nguyễn Hữu Thọ", "Asia/Ho_Chi_Minh"));

        assertThatThrownBy(() -> service.getHousehold(ownerB, household.id()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");

        DeviceResponse device = service.createDevice(
                ownerA,
                CreateDeviceRequest.builder()
                        .householdId(household.id())
                        .name("Máy lạnh phòng khách")
                        .deviceType("AC")
                        .brand("Daikin")
                        .model("FTKC25UAVMV")
                        .serialNumber("SN-1001")
                        .purchaseDate(LocalDate.of(2025, 1, 15))
                        .build());

        assertThatThrownBy(() -> service.updateDevice(
                ownerA,
                device.id(),
                "\"v99\"",
                UpdateDeviceRequest.builder().name("Tên mới").build()))
                .isInstanceOf(EtagSupport.PreconditionException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_VERSION_MISMATCH");

        DeviceResponse updatedDevice = service.updateDevice(
                ownerA,
                device.id(),
                EtagSupport.format(device.version()),
                UpdateDeviceRequest.builder().name("Máy lạnh Inverter").build());
        assertThat(updatedDevice.name()).isEqualTo("Máy lạnh Inverter");

        assertThatThrownBy(() -> service.createWarranty(
                ownerA,
                device.id(),
                CreateWarrantyRequest.builder()
                        .providerName("Daikin VN")
                        .startsOn(LocalDate.of(2026, 5, 10))
                        .endsOn(LocalDate.of(2026, 5, 1))
                        .notes("Invalid dates")
                        .build()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("DATE_ORDER_INVALID");

        VerifyDeviceReferenceResponse verified = service.verifyDeviceReference(device.id(), ownerA);
        assertThat(verified.valid()).isTrue();
        assertThat(verified.deviceType()).isEqualTo("AC");

        VerifyDeviceReferenceResponse forbiddenVerify = service.verifyDeviceReference(device.id(), ownerB);
        assertThat(forbiddenVerify.valid()).isFalse();

        MaintenanceScheduleResponse schedule = service.createSchedule(
                ownerA,
                device.id(),
                new CreateMaintenanceScheduleRequest(
                        "Vệ sinh lưới lọc định kỳ",
                        6,
                        LocalDate.now().plusDays(6)));

        int count = service.enqueueDueMaintenanceReminders(LocalDate.now());
        assertThat(count).isGreaterThanOrEqualTo(1);

        UUID expectedDetId = UUID.nameUUIDFromBytes(
                ("maint-due-" + schedule.id() + "-" + schedule.dueOn()).getBytes(StandardCharsets.UTF_8));
        HouseholdOutboxEvent dueEvent = outboxEventRepository.findById(expectedDetId).orElseThrow();
        assertThat(dueEvent.getEventType()).isEqualTo("maintenance.reminder.due.v1");

        assertThatThrownBy(() -> service.updateSchedule(
                ownerA,
                schedule.id(),
                UpdateMaintenanceScheduleRequest.builder().dueOn(LocalDate.now().plusDays(15)).build()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("SCHEDULE_ALREADY_NOTIFIED");
    }

    @Test
    void autoActivatesWarrantyFromDeliveredOrderLineVerifiesEligibilityAndRecordsWarrantyCareHistory() {
        String buyer = "kc-buyer-warranty-1";
        UUID orgId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID orderId = UUID.randomUUID();
        UUID orderLineId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();

        String deliveredEventJson = """
                {"eventId":"%s","eventType":"order.line.delivered.v1","data":{"orderId":"%s","orderLineId":"%s","buyerProfileId":"%s","organizationId":"%s","merchantName":"Điện Lạnh Bách Khoa Sài Gòn","productId":"%s","productName":"Màng lọc RO DOW Filmtec 100GPD","category":"WATER_PURIFIER","brand":"Filmtec","productType":"MAJOR_PART","deviceEligibility":"REQUIRED","warrantyMonths":12,"returnWindowDays":15}}
                """.formatted(UUID.randomUUID(), orderId, orderLineId, buyer, orgId, productId).strip();

        eventConsumer.onDomainEvent(deliveredEventJson);
        eventConsumer.onDomainEvent(deliveredEventJson); // idempotent duplicate test

        List<DeviceResponse> devices = service.devicesPage(buyer, null, 1, 20).items();
        assertThat(devices).hasSize(1);
        DeviceResponse autoDevice = devices.getFirst();
        assertThat(autoDevice.deviceType()).isEqualTo("WATER_PURIFIER");

        List<WarrantyResponse> warranties = service.listWarranties(buyer, autoDevice.id());
        assertThat(warranties).hasSize(1);
        WarrantyResponse autoWarranty = warranties.getFirst();
        assertThat(autoWarranty.source()).isEqualTo("ORDER_AUTO_ACTIVATED");
        assertThat(autoWarranty.organizationId()).isEqualTo(orgId);
        assertThat(autoWarranty.status()).isEqualTo(EntityStatus.ACTIVE.name());

        VerifyWarrantyResponse verifyOk = service.verifyWarrantyEligibility(autoWarranty.id(), buyer);
        assertThat(verifyOk.valid()).isTrue();
        assertThat(verifyOk.expired()).isFalse();
        assertThat(verifyOk.organizationId()).isEqualTo(orgId);

        UUID bookingId = UUID.randomUUID();
        String completedBookingJson = """
                {"eventId":"%s","eventType":"booking.completed.v1","data":{"bookingId":"%s","deviceId":"%s","requesterProfileId":"%s","bookingType":"WARRANTY_CLAIM","serviceName":"Bảo hành Màng lọc RO"}}
                """.formatted(UUID.randomUUID(), bookingId, autoDevice.id(), buyer).strip();

        // D-11.5: booking.completed.v1 must NOT append CareRecord before acceptance.
        eventConsumer.onDomainEvent(completedBookingJson);
        assertThat(service.listCareRecords(buyer, autoDevice.id())).isEmpty();

        String acceptedBookingJson = """
                {"eventId":"%s","eventType":"booking.accepted.v1","data":{"bookingId":"%s","deviceId":"%s","requesterProfileId":"%s","bookingType":"WARRANTY_CLAIM","serviceName":"Bảo hành Màng lọc RO","providerName":"HomeCare Provider","serviceCategoryCode":"APPLIANCE_REPAIR","serviceCategoryName":"Sửa chữa thiết bị","acceptedAt":"2026-11-24T10:00:00Z"}}
                """.formatted(UUID.randomUUID(), bookingId, autoDevice.id(), buyer).strip();
        eventConsumer.onDomainEvent(acceptedBookingJson);

        List<CareRecordResponse> careRecords = service.listCareRecords(buyer, autoDevice.id());
        assertThat(careRecords).hasSize(1);
        assertThat(careRecords.getFirst().kind()).isEqualTo("WARRANTY_REPAIR");
        assertThat(careRecords.getFirst().bookingId()).isEqualTo(bookingId);
        assertThat(careRecords.getFirst().source()).isEqualTo("BOOKING_VERIFIED");
        assertThat(careRecords.getFirst().providerName()).isEqualTo("HomeCare Provider");
        assertThat(careRecords.getFirst().serviceCategoryCode()).isEqualTo("APPLIANCE_REPAIR");
        assertThat(careRecords.getFirst().serviceCategoryName()).isEqualTo("Sửa chữa thiết bị");

        assertThatThrownBy(() -> service.warrantiesPage(personalActor("spoofing-org-user"), orgId, 1, 20))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");
        assertThatThrownBy(() -> service.warrantiesPage(orgTechActor("tech-no-read", orgId), orgId, 1, 20))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");

        assertThat(service.warrantiesPage(orgStaffActor("valid-org-user", orgId), orgId, 1, 20).items()).hasSize(1);
    }

    @Test
    void preventsWarrantyForgeryProtectsStoreWarrantiesAndAllowsOrgOperatorPersonalWarranties() {
        String owner = "kc-warranty-security-user";
        UUID fakeOrgId = UUID.randomUUID();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("Home", "Address", null));
        var device = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id())
                .name("AC")
                .deviceType("AC")
                .brand("Daikin")
                .model("M1")
                .purchaseDate(LocalDate.now())
                .build());

        WarrantyResponse manualWarranty = service.createWarranty(
                owner,
                device.id(),
                new CreateWarrantyRequest("Manual", LocalDate.now(), LocalDate.now().plusYears(1), null, null, fakeOrgId));
        assertThat(manualWarranty.organizationId()).isNull();
        assertThat(manualWarranty.source()).isEqualTo("MANUAL");

        VerifyWarrantyResponse eligibility = service.verifyWarrantyEligibility(manualWarranty.id(), owner);
        assertThat(eligibility.valid()).isFalse();
        assertThat(eligibility.expired()).isFalse();
        assertThat(eligibility.status()).isEqualTo("NOT_STORE_WARRANTY");

        // Org operator without org scope sees their own personal warranties
        var personalPage = service.warrantiesPage(personalActor(owner), null, 1, 20);
        assertThat(personalPage.items()).extracting(WarrantyResponse::id).contains(manualWarranty.id());

        // Auto-activated store warranty cannot be updated or deleted by owner
        UUID storeOrgId = UUID.randomUUID();
        String deliveredEventJson = """
                {"eventId":"%s","eventType":"order.line.delivered.v1","data":{"orderId":"%s","orderLineId":"%s","buyerProfileId":"%s","organizationId":"%s","merchantName":"Store X","productId":"%s","productName":"Filter","category":"WATER_PURIFIER","brand":"B","productType":"MAJOR_PART","deviceEligibility":"REQUIRED","warrantyMonths":12,"returnWindowDays":15}}
                """.formatted(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), owner, storeOrgId, UUID.randomUUID()).strip();
        eventConsumer.onDomainEvent(deliveredEventJson);

        WarrantyResponse storeWarranty = service.listWarranties(owner, service.devicesPage(owner, null, 1, 20).items().stream()
                        .filter(d -> d.deviceType().equals("WATER_PURIFIER")).findFirst().orElseThrow().id())
                .getFirst();
        assertThatThrownBy(() -> service.updateWarranty(
                owner,
                storeWarranty.id(),
                new UpdateWarrantyRequest("Tampered", null, LocalDate.now().plusYears(10), null, null, null)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");
        assertThatThrownBy(() -> service.deleteWarranty(owner, storeWarranty.id()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");
        // D-28: Removing a store-originated device with warranty soft-archives it instead of hard-deleting history.
        DeviceRemovalResponse removal = service.removeDevice(owner, storeWarranty.deviceId());
        assertThat(removal.outcome()).isEqualTo("ARCHIVED");
        assertThat(removal.device().status()).isEqualTo("ARCHIVED");
        assertThat(service.listWarranties(owner, storeWarranty.deviceId())).hasSize(1);
    }

    @Test
    void enforcesDeviceArchiveRulesCareRecordImmutabilityWarrantyActivationAndAdminPolicyRbac() {
        String owner = "f2-owner-" + UUID.randomUUID();
        var household = service.createHousehold(owner, new CreateHouseholdRequest("Home F2", "Address", null));

        // Category-default Admin policy (model = null) auto-creates schedule for manual device without model
        ActorContext customerActor = new ActorContext(owner, AccessMode.PERSONAL, null, Set.of("USER"), Set.of(), Set.of(), Set.of());
        ActorContext adminActor = new ActorContext(owner, AccessMode.PERSONAL, null, Set.of(RbacConstants.ROLE_ADMIN), Set.of(), Set.of(), Set.of());
        var policyReq = new CreateMaintenancePolicyRequest("WATER_HEATER", null, "Bảo dưỡng bình nóng lạnh", 12, "APPROVED", null);
        assertThatThrownBy(() -> service.createMaintenancePolicyForAdmin(customerActor, policyReq))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");
        service.createMaintenancePolicyForAdmin(adminActor, policyReq);

        DeviceResponse manualDevice = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id())
                .name("Bình nóng lạnh")
                .deviceType("WATER_HEATER")
                .brand("Ariston")
                .serialNumber("SN-99")
                .purchaseDate(LocalDate.now())
                .build());
        assertThat(manualDevice.originSource()).isEqualTo("MANUAL");
        assertThat(service.listSchedules(owner, manualDevice.id())).isNotEmpty();

        // Fail-closed: if booking-service reports linked booking, removeDevice soft-archives to ARCHIVED
        when(bookingUsageGrpcClient.hasLinkedBookings(manualDevice.id())).thenReturn(true);
        DeviceRemovalResponse archivedOutcome = service.removeDevice(owner, manualDevice.id());
        assertThat(archivedOutcome.outcome()).isEqualTo("ARCHIVED");
        assertThat(archivedOutcome.device().archivedAt()).isNotNull();

        // VerifyDeviceReference distinguishes ARCHIVED status
        VerifyDeviceReferenceResponse archivedRef = service.verifyDeviceReference(manualDevice.id(), owner);
        assertThat(archivedRef.valid()).isFalse();
        assertThat(archivedRef.status()).isEqualTo("ARCHIVED");

        // ARCHIVED device rejects updates and new manual CareRecords
        assertThatThrownBy(() -> service.updateDevice(owner, manualDevice.id(), null,
                UpdateDeviceRequest.builder().name("Edited").build()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("DEVICE_ARCHIVED");
        assertThatThrownBy(() -> service.createCareRecord(owner, manualDevice.id(),
                new CreateCareRecordRequest("MANUAL", Instant.now(), "Outside check", "notes", null)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("DEVICE_ARCHIVED");

        // Active device: manual CareRecord rejects client-supplied bookingId; booking-backed CareRecord is immutable
        DeviceResponse activeDevice = service.createDevice(owner, CreateDeviceRequest.builder()
                .householdId(household.id())
                .name("Máy giặt")
                .deviceType("WASHING_MACHINE")
                .brand("LG")
                .model("FV1409")
                .serialNumber("SN-100")
                .purchaseDate(LocalDate.now())
                .build());
        assertThatThrownBy(() -> service.createCareRecord(owner, activeDevice.id(),
                new CreateCareRecordRequest("PAID_REPAIR", Instant.now(), "Fake", "spoof", UUID.randomUUID())))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");

        UUID bookingId = UUID.randomUUID();
        CareRecordResponse bookingCare = service.recordCareHistoryFromBookingAccepted(
                bookingId, activeDevice.id(), owner, "PAID_REPAIR", "Thay bạc đạn", Instant.now(), "ok");
        assertThatThrownBy(() -> service.updateCareRecord(owner, bookingCare.id(),
                new UpdateCareRecordRequest("PAID_REPAIR", null, "Tampered", null)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("OPERATION_FORBIDDEN");
        assertThatThrownBy(() -> service.deleteCareRecord(owner, bookingCare.id()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("OPERATION_FORBIDDEN");

        // FR-016: recordInstallationCompleted persists activated warranty when serial is present
        Warranty pendingInstallWarranty = warranties.saveAndFlush(Warranty.builder()
                .id(UUID.randomUUID())
                .deviceId(activeDevice.id())
                .ownerProfileId(owner)
                .source("ORDER_AUTO_ACTIVATED")
                .providerName("Store")
                .startsOn(LocalDate.now())
                .endsOn(LocalDate.now().plusMonths(12))
                .coverageMonths(12)
                .startTrigger("INSTALLATION_COMPLETED")
                .status("PENDING_TRIGGER")
                .createdAt(Instant.now())
                .build());
        UUID executorOrgId = UUID.randomUUID();
        UUID installationBookingId = UUID.randomUUID();
        service.recordInstallationCompleted(installationBookingId, activeDevice.id(), null, executorOrgId, Instant.now(), List.of("ev-1"));
        Warranty reloaded = warranties.findById(pendingInstallWarranty.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo("ACTIVE");
        assertThat(reloaded.getWarrantyResponsibleOrgId()).isEqualTo(executorOrgId);
        assertThat(reloaded.getTriggerEvidenceRef()).isEqualTo("ev-1");
        assertThat(service.listCareRecords(owner, activeDevice.id()).stream()
                .filter(record -> installationBookingId.equals(record.bookingId()))
                .findFirst().orElseThrow().source()).isEqualTo("BOOKING_VERIFIED");
    }

    @Test
    void rejectsOrgHeaderOnPersonalHouseholdsAndScopesOrgWarrantiesStrictly() throws Exception {
        UUID orgA = UUID.randomUUID();
        UUID orgB = UUID.randomUUID();
        String buyer = "buyer-w-" + UUID.randomUUID();
        eventConsumer.onDomainEvent("""
                {"eventId":"%s","eventType":"order.line.delivered.v1","data":{"orderId":"%s","orderLineId":"%s","buyerProfileId":"%s","organizationId":"%s","merchantName":"Store A","productId":"%s","productName":"AC","category":"AC","brand":"B","productType":"MAJOR_PART","warrantyMonths":12,"returnWindowDays":15}}
                """.formatted(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), buyer, orgA, UUID.randomUUID()).strip());

        var mvc = MockMvcBuilders.webAppContextSetup(webContext)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();

        // Personal households and devices reject X-Organization-Id with 403
        mvc.perform(MockMvcRequestBuilders.get("/api/v1/households")
                        .header("X-Organization-Id", orgA)
                        .with(SecurityMockMvcRequestPostProcessors.jwt().jwt(j -> j.subject(buyer))))
                .andExpect(MockMvcResultMatchers.status().isForbidden());
        mvc.perform(MockMvcRequestBuilders.get("/api/v1/devices")
                        .header("X-Organization-Id", orgA)
                        .with(SecurityMockMvcRequestPostProcessors.jwt().jwt(j -> j.subject(buyer))))
                .andExpect(MockMvcResultMatchers.status().isForbidden());

        // ORG_TECHNICIAN without warranty:read cannot list org warranties
        when(providerOrgClient.verify(orgA, "tech-only"))
                .thenReturn(VerifiedMembership.of(orgA, "tech-only", "ORG_TECHNICIAN", true));
        mvc.perform(MockMvcRequestBuilders.get("/api/v1/warranties")
                        .header("X-Organization-Id", orgA)
                        .with(SecurityMockMvcRequestPostProcessors.jwt().jwt(j -> j.subject("tech-only"))))
                .andExpect(MockMvcResultMatchers.status().isForbidden());

        // ORG_STAFF with warranty:read sees OrgA warranties and is blocked on mismatched ?organizationId=OrgB
        when(providerOrgClient.verify(orgA, "staff-a"))
                .thenReturn(VerifiedMembership.of(orgA, "staff-a", "ORG_STAFF", true));
        mvc.perform(MockMvcRequestBuilders.get("/api/v1/warranties")
                        .header("X-Organization-Id", orgA)
                        .with(SecurityMockMvcRequestPostProcessors.jwt().jwt(j -> j.subject("staff-a"))))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.data.pagination.totalItems").value(1));
        mvc.perform(MockMvcRequestBuilders.get("/api/v1/warranties?organizationId=" + orgB)
                        .header("X-Organization-Id", orgA)
                        .with(SecurityMockMvcRequestPostProcessors.jwt().jwt(j -> j.subject("staff-a"))))
                .andExpect(MockMvcResultMatchers.status().isForbidden());

        // Global admin without membership in OrgA is blocked in ORGANIZATION mode, but allowed via PERSONAL mode ?organizationId=
        when(providerOrgClient.verify(orgA, "global-admin"))
                .thenReturn(VerifiedMembership.of(orgA, "global-admin", null, false));
        mvc.perform(MockMvcRequestBuilders.get("/api/v1/warranties")
                        .header("X-Organization-Id", orgA)
                        .with(SecurityMockMvcRequestPostProcessors.jwt().jwt(j -> j.subject("global-admin").claim("user_roles", List.of("ADMIN")))))
                .andExpect(MockMvcResultMatchers.status().isForbidden());
        mvc.perform(MockMvcRequestBuilders.get("/api/v1/warranties?organizationId=" + orgA)
                        .with(SecurityMockMvcRequestPostProcessors.jwt().jwt(j -> j.subject("global-admin").claim("user_roles", List.of("ADMIN")))))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.data.pagination.totalItems").value(1));
    }

    @Test
    void householdsAndDevicesPaginateAtDatabaseLevel() {
        String user = "paged-hh-" + UUID.randomUUID();
        var h1 = service.createHousehold(user, new CreateHouseholdRequest("Home 1", "Addr 1", null));
        service.createHousehold(user, new CreateHouseholdRequest("Home 2", "Addr 2", null));
        service.createDevice(user, CreateDeviceRequest.builder()
                .householdId(h1.id()).name("D1").deviceType("AC").brand("B").model("M1")
                .purchaseDate(LocalDate.now()).build());
        service.createDevice(user, CreateDeviceRequest.builder()
                .householdId(h1.id()).name("D2").deviceType("AC").brand("B").model("M2")
                .purchaseDate(LocalDate.now()).build());

        var hPage = service.householdsPage(user, 1, 1);
        assertThat(hPage.items()).hasSize(1);
        assertThat(hPage.pagination().totalItems()).isEqualTo(2);

        var dPage = service.devicesPage(user, null, 1, 1);
        assertThat(dPage.items()).hasSize(1);
        assertThat(dPage.pagination().totalItems()).isEqualTo(2);
    }

    @Test
    void targetedPartDeliveryDoesNotCreateReplacementDevice() {
        String buyer = "targeted-part-" + UUID.randomUUID();
        UUID targetDeviceId = UUID.randomUUID();
        String deliveredEventJson = """
                {"eventId":"%s","eventType":"order.line.delivered.v1","data":{"orderId":"%s","orderLineId":"%s","targetDeviceId":"%s","buyerProfileId":"%s","organizationId":"%s","merchantName":"Điện Lạnh Bách Khoa","productId":"%s","productName":"Lưới lọc Daikin","category":"AC","brand":"Daikin","productType":"SMALL_PART","model":"FTKF25","deviceEligibility":"REQUIRED","warrantyStartTrigger":"DELIVERY_DATE","warrantyMonths":12,"quantityDelivered":1,"unitKeys":["%s:1"]}}
                """.formatted(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), targetDeviceId,
                        buyer, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()).strip();

        eventConsumer.onDomainEvent(deliveredEventJson);

        assertThat(service.devicesPage(buyer, null, 1, 20).items()).isEmpty();
    }

    @Test
    void targetedPartDeliveryPopulatesLinkedPartOrdersAndAttachesPartsWarrantyToExistingDevice() {
        String buyer = "part-link-" + UUID.randomUUID();
        var hh = service.createHousehold(buyer, new HouseholdDtos.CreateHouseholdRequest("Nhà", "12 Lê Lợi", "TP. Hồ Chí Minh"));
        var dev = service.createDevice(buyer, new CreateDeviceRequest(
                hh.id(), "Máy lạnh phòng khách", "AC", "Daikin", "FTKF25", null, null, null));

        UUID orderId = UUID.randomUUID();
        UUID orderLineId = UUID.randomUUID();
        String deliveredEventJson = """
                {"eventId":"%s","eventType":"order.line.delivered.v1","data":{"orderId":"%s","orderLineId":"%s","targetDeviceId":"%s","buyerProfileId":"%s","organizationId":"%s","merchantName":"Điện Lạnh Bách Khoa","productId":"%s","productName":"Bo mạch Inverter","category":"AC","brand":"Daikin","productType":"MAJOR_PART","deviceEligibility":"NONE","warrantyMonths":12,"quantityDelivered":1,"unitKeys":["%s:1"]}}
                """.formatted(UUID.randomUUID(), orderId, orderLineId, dev.id(), buyer, UUID.randomUUID(), UUID.randomUUID(), orderLineId).strip();

        eventConsumer.onDomainEvent(deliveredEventJson);
        eventConsumer.onDomainEvent(deliveredEventJson);

        assertThat(service.devicesPage(buyer, null, 1, 20).items()).hasSize(1);
        var lifecycle = service.getDeviceLifecycle(buyer, dev.id());
        assertThat(lifecycle.linkedPartOrders()).containsExactly(orderId);
        assertThat(warranties.findByDeviceIdOrderByEndsOnDesc(dev.id()))
                .anySatisfy(w -> {
                    assertThat(w.getWarrantyCategory()).isEqualTo("PARTS");
                    assertThat(w.getOrderLineId()).isEqualTo(orderLineId);
                });
    }

    @Test
    void productRefundVoidsProductWarrantyWhilePreservingDeviceAndWorkmanshipWarranty() {
        String buyer = "refund-warr-" + UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID orderLineId = UUID.randomUUID();
        UUID orgId = UUID.randomUUID();
        String deliveredJson = """
                {"eventId":"%s","eventType":"order.line.delivered.v1","data":{"orderId":"%s","orderLineId":"%s","buyerProfileId":"%s","organizationId":"%s","merchantName":"Shop Test","productId":"%s","productName":"Máy lọc nước","category":"WATER_PURIFIER","brand":"Karofi","productType":"LARGE_APPLIANCE","deviceEligibility":"REQUIRED","warrantyStartTrigger":"DELIVERY_DATE","warrantyMonths":12,"quantityDelivered":1,"unitKeys":["%s:1"]}}
                """.formatted(UUID.randomUUID(), orderId, orderLineId, buyer, orgId, UUID.randomUUID(), orderLineId).strip();
        eventConsumer.onDomainEvent(deliveredJson);

        DeviceResponse dev = service.devicesPage(buyer, null, 1, 20).items().getFirst();
        warranties.saveAndFlush(Warranty.builder()
                .id(UUID.randomUUID())
                .deviceId(dev.id())
                .ownerProfileId(buyer)
                .organizationId(orgId)
                .warrantyCategory("WORKMANSHIP")
                .warrantyIssuer("PROVIDER")
                .source("BOOKING_ACCEPTANCE")
                .providerName("Thợ A")
                .startsOn(LocalDate.now())
                .endsOn(LocalDate.now().plusDays(30))
                .status(EntityStatus.ACTIVE.name())
                .validityStatus("ACTIVE")
                .build());

        String refundJson = """
                {"eventId":"%s","eventType":"order.refund.succeeded.v1","data":{"orderId":"%s","orderLineId":"%s","quantity":1}}
                """.formatted(UUID.randomUUID(), orderId, orderLineId).strip();
        eventConsumer.onDomainEvent(refundJson);

        List<Warranty> all = warranties.findByDeviceIdOrderByEndsOnDesc(dev.id());
        assertThat(all).hasSize(2);
        assertThat(all).anySatisfy(w -> {
            assertThat(w.getWarrantyCategory()).isEqualTo("PRODUCT_MANUFACTURER");
            assertThat(w.getValidityStatus()).isEqualTo("REVOKED");
            assertThat(w.getStatus()).isEqualTo("CANCELLED");
        });
        assertThat(all).anySatisfy(w -> {
            assertThat(w.getWarrantyCategory()).isEqualTo("WORKMANSHIP");
            assertThat(w.getStatus()).isEqualTo(EntityStatus.ACTIVE.name());
        });
    }

    @Test
    void unitLevelOrderLineDeliveredRespectsDeviceEligibilityModelAndWarrantyStartTriggers() {
        String buyer = "kc-buyer-mvp0-" + UUID.randomUUID();
        UUID orgId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID lineRequired = UUID.randomUUID();
        UUID productRequired = UUID.randomUUID();

        // 1. quantity=2, deviceEligibility=REQUIRED, model="Daikin-FTKY25" replayed 3 times -> 2 Devices + 2 Warranties
        String requiredEventJson = """
                {"eventId":"%s","eventType":"order.line.delivered.v1","data":{"orderId":"%s","orderLineId":"%s","buyerProfileId":"%s","organizationId":"%s","merchantName":"Điện Lạnh Sài Gòn","productId":"%s","productName":"Máy lạnh Daikin Inverter","category":"AC","brand":"Daikin","productType":"LARGE_APPLIANCE","model":"Daikin-FTKY25","deviceEligibility":"REQUIRED","warrantyStartTrigger":"DELIVERY_DATE","warrantyMonths":24,"quantityDelivered":2,"unitKeys":["%s:1","%s:2"],"shippingWardName":"Phường Bến Nghé","shippingProvinceName":"TP. Hồ Chí Minh"}}
                """.formatted(UUID.randomUUID(), orderId, lineRequired, buyer, orgId, productRequired, lineRequired, lineRequired).strip();

        eventConsumer.onDomainEvent(requiredEventJson);
        eventConsumer.onDomainEvent(requiredEventJson);
        eventConsumer.onDomainEvent(requiredEventJson);

        List<DeviceResponse> buyerDevices = service.devicesPage(buyer, null, 1, 20).items();
        assertThat(buyerDevices).hasSize(2);
        assertThat(buyerDevices).extracting(DeviceResponse::model).containsOnly("Daikin-FTKY25");
        assertThat(warranties.findAllByOrderLineId(lineRequired)).hasSize(2);
        assertThat(service.householdsPage(buyer, 1, 10).items().getFirst().address())
                .isEqualTo("Phường Bến Nghé, TP. Hồ Chí Minh");

        // 2. deviceEligibility=NONE, warrantyMonths=6 -> 0 new Devices, 1 OrderLine-linked Warranty (deviceId == null)
        UUID linePart = UUID.randomUUID();
        String partEventJson = """
                {"eventId":"%s","eventType":"order.line.delivered.v1","data":{"orderId":"%s","orderLineId":"%s","buyerProfileId":"%s","organizationId":"%s","merchantName":"Điện Lạnh Sài Gòn","productId":"%s","productName":"Tụ điện 35uF","category":"AC","brand":"Panasonic","productType":"SMALL_PART","deviceEligibility":"NONE","warrantyStartTrigger":"DELIVERY_DATE","warrantyMonths":6,"quantityDelivered":3,"unitKeys":["%s:1","%s:2","%s:3"]}}
                """.formatted(UUID.randomUUID(), orderId, linePart, buyer, orgId, UUID.randomUUID(), linePart, linePart, linePart).strip();

        eventConsumer.onDomainEvent(partEventJson);
        eventConsumer.onDomainEvent(partEventJson);

        assertThat(service.devicesPage(buyer, null, 1, 20).items()).hasSize(2);
        var partWarranties = warranties.findAllByOrderLineId(linePart);
        assertThat(partWarranties).hasSize(1);
        assertThat(partWarranties.getFirst().getDeviceId()).isNull();
        assertThat(partWarranties.getFirst().getStatus()).isEqualTo(EntityStatus.ACTIVE.name());

        // 3. warrantyStartTrigger=INSTALLATION_COMPLETED -> Warranty stays PENDING_TRIGGER with null dates
        UUID lineInstallTrigger = UUID.randomUUID();
        String installTriggerJson = """
                {"eventId":"%s","eventType":"order.line.delivered.v1","data":{"orderId":"%s","orderLineId":"%s","buyerProfileId":"%s","organizationId":"%s","merchantName":"Điện Lạnh Sài Gòn","productId":"%s","productName":"Máy nước nóng Ariston","category":"WATER_HEATER","brand":"Ariston","productType":"LARGE_APPLIANCE","model":"AN2-30RS","deviceEligibility":"REQUIRED","warrantyStartTrigger":"INSTALLATION_COMPLETED","warrantyMonths":18,"quantityDelivered":1,"unitKeys":["%s:1"]}}
                """.formatted(UUID.randomUUID(), orderId, lineInstallTrigger, buyer, orgId, UUID.randomUUID(), lineInstallTrigger).strip();

        eventConsumer.onDomainEvent(installTriggerJson);

        var pendingWarranties = warranties.findAllByOrderLineId(lineInstallTrigger);
        assertThat(pendingWarranties).hasSize(1);
        var pendingW = pendingWarranties.getFirst();
        assertThat(pendingW.getStatus()).isEqualTo("PENDING_TRIGGER");
        assertThat(pendingW.getStartsOn()).isNull();
        assertThat(pendingW.getEndsOn()).isNull();
        assertThat(pendingW.getWarrantyResponsibleOrgId()).isEqualTo(orgId);

        VerifyWarrantyResponse verifyPending = service.verifyWarrantyEligibility(pendingW.getId(), buyer);
        assertThat(verifyPending.valid()).isFalse();
        assertThat(verifyPending.expired()).isFalse();
        assertThat(verifyPending.status()).isEqualTo("PENDING_TRIGGER");
    }

    @Test
    void refundRevokesOnlyExactReturnedUnitKeysAndPartsWarrantyWhilePreservingOtherUnitsAndWorkmanship() {
        String buyer = "buyer-partial-void-" + UUID.randomUUID();
        UUID orgId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID lineId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();

        // Deliver 3 units -> 3 PRODUCT_MANUFACTURER warranties (:1, :2, :3)
        for (int i = 1; i <= 3; i++) {
            String deliveredJson = """
                    {"eventId":"%s","eventType":"order.line.delivered.v1","data":{"orderId":"%s","orderLineId":"%s","buyerProfileId":"%s","organizationId":"%s","merchantName":"Điện Lạnh Sài Gòn","productId":"%s","productName":"Quạt sưởi","category":"OTHER","brand":"Sunhouse","productType":"SMALL_APPLIANCE","model":"SHD7020","deviceEligibility":"REQUIRED","warrantyStartTrigger":"DELIVERY_DATE","warrantyMonths":12,"quantityDelivered":1,"unitKeys":["%s:%d"]}}
                    """.formatted(UUID.randomUUID(), orderId, lineId, buyer, orgId, productId, lineId, i).strip();
            eventConsumer.onDomainEvent(deliveredJson);
        }
        var unit2Device = devices.findByUnitKey(lineId + ":2").orElseThrow();
        warranties.saveAndFlush(Warranty.builder()
                .id(UUID.randomUUID())
                .deviceId(unit2Device.getId())
                .ownerProfileId(buyer)
                .organizationId(orgId)
                .orderId(orderId)
                .orderLineId(lineId)
                .warrantyCategory("WORKMANSHIP")
                .warrantyIssuer("PROVIDER")
                .source("BOOKING_WORKMANSHIP")
                .providerName("Thợ Minh")
                .startsOn(LocalDate.now())
                .endsOn(LocalDate.now().plusDays(30))
                .unitKey("work-" + lineId)
                .status(EntityStatus.ACTIVE.name())
                .build());

        // Refund exact unit :2 -> only unit :2 product warranty becomes REVOKED; :1, :3, and WORKMANSHIP stay ACTIVE
        String refundUnit2Json = """
                {"eventId":"%s","eventType":"order.refund.succeeded.v1","data":{"orderId":"%s","orderLineId":"%s","quantity":1,"unitKeys":["%s:2"]}}
                """.formatted(UUID.randomUUID(), orderId, lineId, lineId).strip();
        eventConsumer.onDomainEvent(refundUnit2Json);

        assertThat(warranties.findByUnitKey(lineId + ":1").orElseThrow().getValidityStatus()).isEqualTo("ACTIVE");
        assertThat(warranties.findByUnitKey(lineId + ":2").orElseThrow().getValidityStatus()).isEqualTo("REVOKED");
        assertThat(warranties.findByUnitKey(lineId + ":3").orElseThrow().getValidityStatus()).isEqualTo("ACTIVE");
        assertThat(warranties.findByUnitKey("work-" + lineId).orElseThrow().getValidityStatus()).isEqualTo("ACTIVE");

        // Linked spare part warranty (PARTS) is also revoked on return refund
        UUID partOrderId = UUID.randomUUID();
        UUID partLineId = UUID.randomUUID();
        service.recordLinkedPartOrderFromDelivery(
                unit2Device.getId(), partOrderId, partLineId, UUID.randomUUID(),
                "Cảm biến nhiệt", buyer, "Khách", orgId, "Cửa hàng A", 6, Instant.now());
        String partRefundJson = """
                {"eventId":"%s","eventType":"order.refund.succeeded.v1","data":{"orderId":"%s","orderLineId":"%s","quantity":1,"unitKeys":["%s:1"]}}
                """.formatted(UUID.randomUUID(), partOrderId, partLineId, partLineId).strip();
        eventConsumer.onDomainEvent(partRefundJson);

        assertThat(warranties.findByUnitKey(partLineId + ":part").orElseThrow().getValidityStatus())
                .isEqualTo("REVOKED");

        // REV-12: DeviceLifecycleResponse exposes full independent warranties list
        var lifecycle = service.getDeviceLifecycle(buyer, unit2Device.getId());
        assertThat(lifecycle.warranties()).hasSizeGreaterThanOrEqualTo(3);
        assertThat(lifecycle.warranties().stream().map(WarrantyResponse::warrantyCategory))
                .contains("PRODUCT_MANUFACTURER", "WORKMANSHIP", "PARTS");
    }

    private static ActorContext personalActor(String userId) {
        return new ActorContext(
                userId,
                AccessMode.PERSONAL,
                null,
                Set.of(RbacConstants.ROLE_CUSTOMER),
                Set.of(),
                Set.of(),
                Set.of());
    }

    private static ActorContext orgStaffActor(String userId, UUID orgId) {
        return new ActorContext(
                userId,
                AccessMode.ORGANIZATION,
                orgId,
                Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(),
                Set.of(RbacConstants.ORG_ROLE_STAFF),
                OrgRolePermissionMapper.permissionsFor(RbacConstants.ORG_ROLE_STAFF));
    }

    private static ActorContext orgTechActor(String userId, UUID orgId) {
        return new ActorContext(
                userId,
                AccessMode.ORGANIZATION,
                orgId,
                Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(),
                Set.of(RbacConstants.ORG_ROLE_TECHNICIAN),
                OrgRolePermissionMapper.permissionsFor(RbacConstants.ORG_ROLE_TECHNICIAN));
    }
}
