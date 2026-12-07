package com.homecare.household.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.web.EtagSupport;
import com.homecare.household.dto.HouseholdDtos.CreateDeviceRequest;
import com.homecare.household.dto.HouseholdDtos.DeviceResponse;
import com.homecare.household.dto.HouseholdDtos.UpdateDeviceRequest;
import com.homecare.household.entity.Device;
import com.homecare.household.repository.DeviceRepository;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class HouseholdDeviceSpecsTest {

    @Autowired
    private HouseholdDomainService domainService;

    @Autowired
    private DeviceRepository deviceRepository;

    @Test
    void deviceSpecsAreOptionalNormalizedExposedInGrpcAndPreservedForLegacyDevices() {
        String ownerId = "cust-specs-" + UUID.randomUUID().toString().substring(0, 8);

        // Legacy device without specs stays valid with null specs
        DeviceResponse legacy = domainService.createDevice(ownerId, CreateDeviceRequest.builder()
                .name("Máy giặt cũ")
                .deviceType("WASHING_MACHINE")
                .brand("LG")
                .model("WF-100")
                .build());
        assertThat(legacy.specs()).isNull();
        var verifyLegacy = domainService.verifyDeviceReference(legacy.id(), ownerId);
        assertThat(verifyLegacy.valid()).isTrue();
        assertThat(verifyLegacy.specsJson()).isNull();

        // Reject malformed spec key or non-scalar nested map
        assertThatThrownBy(() -> domainService.createDevice(ownerId, new CreateDeviceRequest(
                null, "Bad Spec AC", "AIR_CONDITIONER", "Daikin", null, null, null,
                Map.of("bad-key!", 12000))))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo(CommonErrorCode.VALIDATION_FAILED.name()));

        // Create AC with scalar technical specs
        DeviceResponse withSpecs = domainService.createDevice(ownerId, new CreateDeviceRequest(
                null, "Điều hòa phòng ngủ", "AIR_CONDITIONER", "Daikin", "FTKB35", null, null,
                Map.of("cooling_capacity_btu", 12000, "inverter", true, "refrigerant", "R32")));
        assertThat(withSpecs.specs()).containsEntry("cooling_capacity_btu", 12000L);
        assertThat(withSpecs.specs()).containsEntry("inverter", true);

        Device savedEntity = deviceRepository.findById(withSpecs.id()).orElseThrow();
        assertThat(savedEntity.getSpecs()).containsEntry("refrigerant", "R32");

        var verifiedWithSpecs = domainService.verifyDeviceReference(withSpecs.id(), ownerId);
        assertThat(verifiedWithSpecs.specsJson()).contains("\"cooling_capacity_btu\":12000");

        // Clear specs cleanly
        DeviceResponse cleared = domainService.updateDevice(ownerId, withSpecs.id(), EtagSupport.format(withSpecs.version()),
                new UpdateDeviceRequest(null, null, null, null, null, null, null, null, true));
        assertThat(cleared.specs()).isNull();
    }
}
