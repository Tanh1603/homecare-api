package com.homecare.household.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.homecare.common.event.DomainEventContracts;
import tools.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.HashMap;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.homecare.common.error.DomainException;
import com.homecare.household.dto.HouseholdDtos.CreateDeviceRequest;
import com.homecare.household.dto.HouseholdDtos.DeviceResponse;
import com.homecare.household.dto.HouseholdDtos.RegisterSerialRequest;
import com.homecare.household.entity.CareRecord;
import com.homecare.household.repository.CareRecordRepository;
import com.homecare.household.repository.WarrantyRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class DeviceLifecycleIntegrationTest {
    @Autowired HouseholdEventConsumer consumer;
    @Autowired ObjectMapper mapper;

    private String event(String type, Map<String, Object> data) {
        return mapper.writeValueAsString(Map.of("eventType", type, "eventId", UUID.randomUUID(), "data", data));
    }

    private Map<String, Object> delivery(UUID line, String eligibility, int quantity) {
        return new HashMap<>(Map.of("orderId", UUID.randomUUID(), "orderLineId", line,
                "buyerProfileId", "buyer-" + line, "productId", UUID.randomUUID(), "category", "AC",
                "productName", "Filter", "warrantyMonths", 12, "deviceEligibility", eligibility,
                "quantityDelivered", quantity));
    }

    @Test
    void legacyReplayUsesReturnIdOrEventIdAndStillAllowsSeparateRefunds() {
        UUID line = UUID.randomUUID();
        var data = delivery(line, "REQUIRED", 3);
        consumer.onDomainEvent(event(DomainEventContracts.ORDER_LINE_DELIVERED, data));
        data.put("quantity", 1);
        String first = event(DomainEventContracts.ORDER_REFUND_SUCCEEDED, data);
        consumer.onDomainEvent(first);
        consumer.onDomainEvent(first);
        assertThat(warrantyRepository.findAllByOrderLineId(line))
                .filteredOn(w -> "REVOKED".equals(w.getValidityStatus())).hasSize(1);
        data.put("returnId", UUID.randomUUID());
        consumer.onDomainEvent(event(DomainEventContracts.ORDER_REFUND_SUCCEEDED, data));
        consumer.onDomainEvent(event(DomainEventContracts.ORDER_REFUND_SUCCEEDED, data));
        assertThat(warrantyRepository.findAllByOrderLineId(line))
                .filteredOn(w -> "REVOKED".equals(w.getValidityStatus())).hasSize(2);
    }

    @Test
    void refundBeforeDeliveryLeavesOnlyTheOtherUnitActive() {
        UUID line = UUID.randomUUID();
        var data = delivery(line, "REQUIRED", 2);
        var refund = new HashMap<>(data);
        refund.put("unitKeys", List.of(line + ":2"));
        String payload = event(DomainEventContracts.ORDER_REFUND_SUCCEEDED, refund);
        consumer.onDomainEvent(payload);
        consumer.onDomainEvent(event(DomainEventContracts.ORDER_LINE_DELIVERED, data));
        assertThat(warrantyRepository.findByUnitKey(line + ":2").orElseThrow().getValidityStatus()).isEqualTo("REVOKED");
        consumer.onDomainEvent(payload);
        assertThat(warrantyRepository.findByUnitKey(line + ":1").orElseThrow().getValidityStatus()).isEqualTo("ACTIVE");
        assertThat(warrantyRepository.findByUnitKey(line + ":2").orElseThrow().getValidityStatus()).isEqualTo("REVOKED");
    }

    @Test
    void refundedInstallationWarrantyStaysCancelledAcrossActivationAndSerialRegistration() {
        UUID order = UUID.randomUUID();
        UUID line = UUID.randomUUID();
        String owner = "buyer-" + line;
        service.voidProductWarrantyOnReturn(order, line, 1, List.of(line + ":1"), "returned");
        var result = service.autoActivateFromOrderLineDelivered(owner, "Owner", null, "Merchant",
                order, line, UUID.randomUUID(), "AC", "AC", "Brand", "TYPE", "Model", "REQUIRED",
                "INSTALLATION_COMPLETED", 12, 1, List.of(), null).getFirst();
        service.recordInstallationCompleted(UUID.randomUUID(), result.deviceId(), line, null, null, List.of("proof"));
        service.registerSerial(owner, result.deviceId(), new RegisterSerialRequest("SN-" + line));
        var current = warrantyRepository.findById(result.id()).orElseThrow();
        assertThat(current.getStatus()).isEqualTo("CANCELLED");
        assertThat(current.getValidityStatus()).isEqualTo("REVOKED");
        assertThat(result.status()).isEqualTo("CANCELLED");
        assertThatThrownBy(() -> service.voidProductWarrantyOnReturn(UUID.randomUUID(), line, 1, List.of(), "wrong"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void earlyLegacyRefundIsAppliedOnceAfterDelivery() {
        UUID line = UUID.randomUUID();
        var data = delivery(line, "OPTIONAL", 2);
        consumer.onDomainEvent(event(DomainEventContracts.ORDER_REFUND_SUCCEEDED, data));
        String delivered = event(DomainEventContracts.ORDER_LINE_DELIVERED, data);
        consumer.onDomainEvent(delivered);
        consumer.onDomainEvent(delivered);
        assertThat(warrantyRepository.findAllByOrderLineId(line))
                .filteredOn(w -> "REVOKED".equals(w.getValidityStatus())).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"REQUIRED", "OPTIONAL", "NONE", "LINKED"})
    void zeroDeliveryNeverCreatesEntitlements(String eligibility) {
        UUID line = UUID.randomUUID();
        var data = delivery(line, eligibility, 0);
        String owner = "buyer-" + line;
        if ("LINKED".equals(eligibility)) {
            var device = service.createDevice(owner, CreateDeviceRequest.builder().name("AC").deviceType("AC")
                    .brand("Brand").model("Model").purchaseDate(LocalDate.now()).build());
            data.put("targetDeviceId", device.id());
        }
        data.put("unitKeys", List.of(line + ":1"));
        long careCount = careRecordRepository.count();
        int devices = service.devicesPage(owner, null, 1, 20).items().size();
        consumer.onDomainEvent(event(DomainEventContracts.ORDER_LINE_DELIVERED, data));
        assertThat(warrantyRepository.findAllByOrderLineId(line)).isEmpty();
        assertThat(service.devicesPage(owner, null, 1, 20).items()).hasSize(devices);
        assertThat(careRecordRepository.count()).isEqualTo(careCount);
    }


    @Autowired
    private HouseholdDomainService service;

    @Autowired
    private WarrantyRepository warrantyRepository;

    @Autowired
    private CareRecordRepository careRecordRepository;

    @Test
    void replayOfNumberedUnitNeverConsumesLegacyWarranty() {
        UUID line = UUID.randomUUID();
        UUID order = UUID.randomUUID();
        String buyer = "refund-" + line;
        service.autoActivateFromOrderLineDelivered(buyer, "Owner", null, "Shop", order, line, UUID.randomUUID(),
                "AC", "AC", "Brand", "TYPE", "Model", "REQUIRED", "DELIVERY_DATE",
                12, 1, List.of(line + ":1"), null);
        service.autoActivateFromOrderLineDelivered(buyer, "Owner", null, "Shop", order, line, UUID.randomUUID(),
                "AC", "AC", "Brand", "TYPE", "Model", "NONE", "DELIVERY_DATE",
                12, 1, List.of(line + ":1"), null);
        service.voidProductWarrantyOnReturn(order, line, 1, List.of(line + ":1"), null);
        service.voidProductWarrantyOnReturn(order, line, 1, List.of(line + ":1"), null);
        assertThat(warrantyRepository.findByUnitKey(line + ":1").orElseThrow().getValidityStatus()).isEqualTo("REVOKED");
        assertThat(warrantyRepository.findByUnitKey(line + ":orderline").orElseThrow().getValidityStatus()).isEqualTo("ACTIVE");
    }

    @Test
    void zeroQuantityCannotInventDeliveryOrRevokeAnExistingWarranty() {
        UUID line = UUID.randomUUID();
        UUID order = UUID.randomUUID();
        String buyer = "empty-" + line;
        assertThat(service.autoActivateFromOrderLineDelivered(buyer, "Owner", null, "Shop", order, line,
                UUID.randomUUID(), "AC", "AC", "Brand", "TYPE", "Model", "REQUIRED", "DELIVERY_DATE",
                12, 0, List.of(), null)).isEmpty();
        service.autoActivateFromOrderLineDelivered(buyer, "Owner", null, "Shop", order, line, UUID.randomUUID(),
                "AC", "AC", "Brand", "TYPE", "Model", "REQUIRED", "DELIVERY_DATE",
                12, 1, List.of(line + ":1"), null);
        service.voidProductWarrantyOnReturn(order, line, 0, List.of(), null);
        assertThat(warrantyRepository.findByUnitKey(line + ":1").orElseThrow().getValidityStatus()).isEqualTo("ACTIVE");
    }

    @Test
    void installationReplayIsIdempotentAndPartialQuantityDoesNotDuplicateUnits() {
        String owner = "lifecycle-" + UUID.randomUUID();
        UUID orderLine = UUID.randomUUID();
        UUID order = UUID.randomUUID();
        UUID product = UUID.randomUUID();
        var warranties = service.autoActivateFromOrderLineDelivered(
                owner, "Owner", null, "Merchant", order, orderLine, product,
                "AC", "AC", "Brand", "TYPE", "Model", "REQUIRED", "INSTALLATION_COMPLETED",
                12, 1, List.of(), null);
        assertThat(warranties).hasSize(1);
        assertThat(warranties.getFirst().status()).isEqualTo("PENDING_TRIGGER");

        service.autoActivateFromOrderLineDelivered(
                owner, "Owner", null, "Merchant", order, orderLine, product,
                "AC", "AC", "Brand", "TYPE", "Model", "REQUIRED", "INSTALLATION_COMPLETED",
                12, 2, List.of(), null);
        assertThat(warrantyRepository.findAllByOrderLineId(orderLine)).hasSize(2);
    }

    @Test
    void missingSerialStaysPendingUntilSerialRegistrationAndInstallationReplayAddsOneCareRecord() {
        String owner = "lifecycle-" + UUID.randomUUID();
        UUID orderLine = UUID.randomUUID();
        var warranty = service.autoActivateFromOrderLineDelivered(
                owner, "Owner", null, "Merchant", UUID.randomUUID(), orderLine, UUID.randomUUID(),
                "AC", "AC", "Brand", "TYPE", "Model", "REQUIRED", "INSTALLATION_COMPLETED",
                12, 1, List.of(), null).getFirst();
        DeviceResponse device = service.getDevice(owner, warranty.deviceId());

        UUID booking = UUID.randomUUID();
        service.recordInstallationCompleted(booking, device.id(), orderLine, null, null, List.of("evidence-1"));
        assertThat(warrantyRepository.findById(warranty.id()).orElseThrow().getStatus()).isEqualTo("PENDING_SERIAL");
        service.registerSerial(owner, device.id(), new RegisterSerialRequest("SN-" + UUID.randomUUID()));
        assertThat(warrantyRepository.findById(warranty.id()).orElseThrow().getStatus()).isEqualTo("ACTIVE");

        service.recordInstallationCompleted(booking, device.id(), orderLine, null, null, List.of("evidence-1"));
        assertThat(careRecordRepository.findByDeviceIdOrderByOccurredAtDesc(device.id()))
                .filteredOn(CareRecord::getKind, "INSTALLATION")
                .hasSize(1);
    }

    @Test
    void lifecycleIsOwnerScoped() {
        String owner = "lifecycle-" + UUID.randomUUID();
        DeviceResponse device = service.createDevice(owner, CreateDeviceRequest.builder()
                .name("AC")
                .deviceType("AC")
                .brand("Brand")
                .model("Model")
                .purchaseDate(LocalDate.now())
                .build());
        assertThatThrownBy(() -> service.getDeviceLifecycle("other-" + UUID.randomUUID(), device.id()))
                .isInstanceOf(DomainException.class);
    }

    @Test
    void unknownEligibilityDoesNotCreateDevice() {
        String owner = "lifecycle-" + UUID.randomUUID();
        UUID line = UUID.randomUUID();
        var warranties = service.autoActivateFromOrderLineDelivered(
                owner, "Owner", null, "Merchant", UUID.randomUUID(), line, UUID.randomUUID(),
                "Part", "PART", "Brand", "TYPE", "Model", "UNKNOWN", "DELIVERY_DATE",
                6, 1, List.of(), null);
        assertThat(warranties).hasSize(1);
        assertThat(warranties.getFirst().deviceId()).isNull();
    }

    @Test
    void installationEventRequiresEvidence() {
        assertThatThrownBy(() -> service.recordInstallationCompleted(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null, null, List.of()))
                .isInstanceOf(DomainException.class);
    }

    @Test
    void duplicateDeliveryAndRefundEventsReplayed100TimesRemainIdempotent() {
        String owner = "replay100-" + UUID.randomUUID();
        UUID order = UUID.randomUUID();
        UUID line = UUID.randomUUID();
        UUID product = UUID.randomUUID();
        List<String> units = List.of(line + ":1", line + ":2");

        for (int i = 0; i < 100; i++) {
            service.autoActivateFromOrderLineDelivered(
                    owner, "Owner", null, "Shop", order, line, product,
                    "AC", "AC", "Brand", "LARGE_APPLIANCE", "M1", "REQUIRED", "DELIVERY_DATE",
                    12, 2, units, null);
        }
        assertThat(warrantyRepository.findAllByOrderLineId(line)).hasSize(2);

        for (int i = 0; i < 100; i++) {
            service.voidProductWarrantyOnReturn(order, line, 1, List.of(line + ":1"), null);
        }
        assertThat(warrantyRepository.findByUnitKey(line + ":1").orElseThrow().getValidityStatus()).isEqualTo("REVOKED");
        assertThat(warrantyRepository.findByUnitKey(line + ":2").orElseThrow().getValidityStatus()).isEqualTo("ACTIVE");
    }

    @Test
    void outOfOrderRefundBeforeDeliveryKeepsUnitRevoked() {
        String owner = "ooo-" + UUID.randomUUID();
        UUID order = UUID.randomUUID();
        UUID line = UUID.randomUUID();
        UUID product = UUID.randomUUID();

        // Refund arrives BEFORE Delivery
        service.voidProductWarrantyOnReturn(order, line, 1, List.of(line + ":1"), null);

        service.autoActivateFromOrderLineDelivered(
                owner, "Owner", null, "Shop", order, line, product,
                "AC", "AC", "Brand", "LARGE_APPLIANCE", "M1", "REQUIRED", "DELIVERY_DATE",
                12, 2, List.of(line + ":1", line + ":2"), null);

        assertThat(warrantyRepository.findByUnitKey(line + ":1").orElseThrow().getValidityStatus()).isEqualTo("REVOKED");
        assertThat(warrantyRepository.findByUnitKey(line + ":2").orElseThrow().getValidityStatus()).isEqualTo("ACTIVE");
    }
}
