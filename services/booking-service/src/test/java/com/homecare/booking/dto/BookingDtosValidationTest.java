package com.homecare.booking.dto;

import static org.assertj.core.api.Assertions.assertThat;

import com.homecare.booking.dto.BookingDtos.AvailabilityPreviewRequest;
import com.homecare.booking.dto.BookingDtos.BookingResponse;
import com.homecare.booking.dto.BookingDtos.CreateBookingRequest;
import com.homecare.booking.dto.BookingDtos.CreateWorkUpdateRequest;
import com.homecare.booking.dto.PartsDtos.PartsUsageResponse;
import com.homecare.booking.dto.PartsDtos.RecordPartsUsageRequest;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class BookingDtosValidationTest {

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
        UUID serviceId = UUID.fromString("11111111-1111-4111-8111-111111111111");
        UUID bookingId = UUID.fromString("22222222-2222-4222-8222-222222222222");
        Instant start = Instant.parse("2026-12-07T08:00:00Z");

        CreateBookingRequest bookingReq = OBJECT_MAPPER.readValue("""
                {
                  "offeringId": "11111111-1111-4111-8111-111111111111",
                  "scheduledAt": "2026-12-07T08:00:00Z",
                  "address": "123 Lê Lợi"
                }
                """, CreateBookingRequest.class);
        assertThat(bookingReq.serviceId()).isEqualTo(serviceId);
        assertThat(bookingReq.preferredStart()).isEqualTo(start);
        assertThat(bookingReq.bookingType()).isNull();
        assertThat(bookingReq.issueMediaIds()).isNull();

        CreateWorkUpdateRequest updateReq = OBJECT_MAPPER.readValue("""
                {
                  "status": "STARTED",
                  "notes": "Đã tới nơi"
                }
                """, CreateWorkUpdateRequest.class);
        assertThat(updateReq.kind()).isEqualTo("STARTED");
        assertThat(updateReq.note()).isEqualTo("Đã tới nơi");
        assertThat(updateReq.extraCost()).isNull();
        assertThat(new CreateWorkUpdateRequest("STARTED", null).evidenceIds()).isEmpty();

        AvailabilityPreviewRequest previewReq = OBJECT_MAPPER.readValue("""
                {
                  "offeringId": "11111111-1111-4111-8111-111111111111",
                  "scheduledAt": "2026-12-07T08:00:00Z"
                }
                """, AvailabilityPreviewRequest.class);
        assertThat(previewReq.serviceId()).isEqualTo(serviceId);
        assertThat(previewReq.preferredStart()).isEqualTo(start);

        BookingResponse booking = BookingResponse.builder()
                .id(bookingId)
                .requesterProfileId("cust-1")
                .requesterName("Nguyễn An")
                .serviceId(serviceId)
                .serviceName("Vệ sinh điều hòa")
                .bookingType("STANDARD")
                .purpose("REPAIR")
                .deviceType("AC")
                .preferredStart(start)
                .address("123 Lê Lợi")
                .status("REQUESTED")
                .allocationStatus("UNALLOCATED")
                .quotedPrice(250_000L)
                .version(0L)
                .createdAt(start)
                .updatedAt(start)
                .history(List.of())
                .workUpdates(List.of())
                .rescheduleCount(0)
                .inspectionFeePolicy("NO_FEE")
                .issueMediaIds(List.of())
                .providerName("An Tâm")
                .serviceCategoryCode("AC")
                .serviceCategoryName("Điều hòa")
                .build();
        JsonNode bookingTree = OBJECT_MAPPER.readTree(OBJECT_MAPPER.writeValueAsString(booking));
        assertThat(bookingTree.get("id").asString()).isEqualTo(bookingId.toString());
        assertThat(bookingTree.get("quotedPrice").asLong()).isEqualTo(250_000L);
        assertThat(bookingTree.get("history").isArray()).isTrue();

        PartsUsageResponse usage = PartsUsageResponse.builder()
                .id(bookingId)
                .bookingId(bookingId)
                .partName("Tụ đề")
                .partCode("CAP-1")
                .quantity(1)
                .partSource("PROVIDER_SUPPLIER")
                .unitPrice(150_000L)
                .partsWarrantyStatus("AVAILABLE")
                .warrantyIssuer("ORG")
                .warrantyDurationDays(90)
                .warrantyTerms("3 tháng")
                .recordedByProfileId("tech-1")
                .createdAt(start)
                .build();
        JsonNode usageTree = OBJECT_MAPPER.readTree(OBJECT_MAPPER.writeValueAsString(usage));
        assertThat(usageTree.get("partName").asString()).isEqualTo("Tụ đề");
        assertThat(usageTree.get("orderLineId").isNull()).isTrue();
    }

    @Test
    void enforcesBeanValidationOnCreateBookingWorkUpdateAndPartsUsage() {
        var invalidBooking = CreateBookingRequest.builder().build();
        assertThat(validator.validate(invalidBooking))
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactly("serviceId");

        var overlengthClientRequestId = CreateBookingRequest.builder()
                .serviceId(UUID.randomUUID())
                .clientRequestId("a".repeat(129))
                .build();
        assertThat(validator.validate(overlengthClientRequestId))
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactly("clientRequestId");

        var maxLengthClientRequestId = CreateBookingRequest.builder()
                .serviceId(UUID.randomUUID())
                .clientRequestId("a".repeat(128))
                .build();
        assertThat(validator.validate(maxLengthClientRequestId)).isEmpty();

        var invalidUpdate = CreateWorkUpdateRequest.builder().kind(" ").extraCost(-1L).build();
        assertThat(validator.validate(invalidUpdate))
                .extracting(v -> v.getPropertyPath().toString())
                .contains("kind", "extraCost");

        var invalidParts = RecordPartsUsageRequest.builder()
                .partName(" ")
                .quantity(0)
                .partSource("")
                .unitPrice(-10L)
                .warrantyDurationDays(-1)
                .build();
        assertThat(validator.validate(invalidParts))
                .extracting(v -> v.getPropertyPath().toString())
                .contains("partName", "quantity", "partSource", "unitPrice", "warrantyDurationDays");
    }
}
