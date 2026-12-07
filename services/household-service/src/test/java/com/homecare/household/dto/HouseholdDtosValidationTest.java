package com.homecare.household.dto;

import static org.assertj.core.api.Assertions.*;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.homecare.household.dto.HouseholdDtos.CareRecordResponse;
import com.homecare.household.dto.HouseholdDtos.CreateCareRecordRequest;
import com.homecare.household.dto.HouseholdDtos.CreateDeviceRequest;
import com.homecare.household.dto.HouseholdDtos.CreateHouseholdRequest;
import com.homecare.household.dto.HouseholdDtos.CreateMaintenanceScheduleRequest;
import com.homecare.household.dto.HouseholdDtos.CreateWarrantyRequest;
import com.homecare.household.dto.HouseholdDtos.DeviceResponse;
import com.homecare.household.dto.HouseholdDtos.UpdateDeviceRequest;
import com.homecare.household.dto.HouseholdDtos.UpdateMaintenanceScheduleRequest;
import com.homecare.household.dto.HouseholdDtos.WarrantyResponse;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class HouseholdDtosValidationTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    @Test
    void preservesJsonAliasesFlatContractAndNullableDefaults() throws Exception {
        UUID id = UUID.fromString("11111111-1111-4111-8111-111111111111");
        UUID householdId = UUID.fromString("22222222-2222-4222-8222-222222222222");
        LocalDate start = LocalDate.of(2026, 12, 1);
        LocalDate end = LocalDate.of(2027, 12, 1);
        Instant now = Instant.parse("2026-12-07T08:00:00Z");

        CreateDeviceRequest deviceReq = OBJECT_MAPPER.readValue("""
                {
                  "name": "Điều hòa phòng ngủ",
                  "type": "AIR_CONDITIONER",
                  "brand": "Daikin"
                }
                """, CreateDeviceRequest.class);
        assertThat(deviceReq.deviceType()).isEqualTo("AIR_CONDITIONER");
        assertThat(deviceReq.specs()).isNull();

        CreateWarrantyRequest warrantyReq = OBJECT_MAPPER.readValue("""
                {
                  "providerName": "Daikin VN",
                  "startDate": "2026-12-01",
                  "endDate": "2027-12-01",
                  "coverageSummary": "Bảo hành chính hãng"
                }
                """, CreateWarrantyRequest.class);
        assertThat(warrantyReq.startsOn()).isEqualTo(start);
        assertThat(warrantyReq.endsOn()).isEqualTo(end);
        assertThat(warrantyReq.notes()).isEqualTo("Bảo hành chính hãng");
        assertThat(warrantyReq.organizationId()).isNull();

        CreateCareRecordRequest careReq = OBJECT_MAPPER.readValue("""
                {
                  "careType": "MAINTENANCE",
                  "performedAt": "2026-12-07T08:00:00Z",
                  "title": "Vệ sinh định kỳ"
                }
                """, CreateCareRecordRequest.class);
        assertThat(careReq.kind()).isEqualTo("MAINTENANCE");
        assertThat(careReq.occurredAt()).isEqualTo(now);

        DeviceResponse device = new DeviceResponse(
                id, householdId, "owner-1", "Máy lạnh", "AIR_CONDITIONER", "AIR_CONDITIONER",
                "Daikin", "FTKB35", "SN-1", start, "ACTIVE", "MANUAL", null, 0L, now, now,
                Map.of("cooling_capacity_btu", 12000));
        JsonNode deviceTree = OBJECT_MAPPER.readTree(OBJECT_MAPPER.writeValueAsString(device));
        assertThat(deviceTree.get("deviceType").asString()).isEqualTo("AIR_CONDITIONER");
        assertThat(deviceTree.get("specs").get("cooling_capacity_btu").asInt()).isEqualTo(12000);

        WarrantyResponse warranty = new WarrantyResponse(
                id, id, null, null, null, null, "MANUAL", "Daikin VN", "Nguyễn An",
                start, start, end, end, "Ghi chú", "Ghi chú", null, "ACTIVE", null, null, now,
                "PRODUCT_MANUFACTURER", "MANUFACTURER", "UNVERIFIED", "ACTIVE", null, null, null, null, 0L, null);
        JsonNode warrantyTree = OBJECT_MAPPER.readTree(OBJECT_MAPPER.writeValueAsString(warranty));
        assertThat(warrantyTree.get("warrantyCategory").asString()).isEqualTo("PRODUCT_MANUFACTURER");
        assertThat(warrantyTree.get("organizationId").isNull()).isTrue();

        CareRecordResponse care = new CareRecordResponse(
                id, id, "MAINTENANCE", "MAINTENANCE", now, now, "Vệ sinh", null,
                null, now, "SELF_REPORTED", null, null, null, null, null, now);
        JsonNode careTree = OBJECT_MAPPER.readTree(OBJECT_MAPPER.writeValueAsString(care));
        assertThat(careTree.get("source").asString()).isEqualTo("SELF_REPORTED");
    }

    @Test
    void enforcesBeanValidationAndBuilderSemanticsOnHouseholdRequests() {
        assertThat(validator.validate(new CreateHouseholdRequest("  ", null, null)))
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactly("name");

        var invalidDevice = CreateDeviceRequest.builder().name(" ").deviceType("").brand("").build();
        assertThat(validator.validate(invalidDevice))
                .extracting(v -> v.getPropertyPath().toString())
                .contains("name", "deviceType", "brand");

        var invalidSchedule = new CreateMaintenanceScheduleRequest(" ", null, null);
        assertThat(validator.validate(invalidSchedule))
                .extracting(v -> v.getPropertyPath().toString())
                .contains("title", "dueOn");

        assertThat(UpdateDeviceRequest.builder().name("Updated").build().specs()).isNull();
        assertThat(UpdateMaintenanceScheduleRequest.builder().status("PAUSED").build().reminderEnabled()).isNull();
    }
}
