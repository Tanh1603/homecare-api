package com.homecare.commerce.dto;

import static org.assertj.core.api.Assertions.assertThat;

import com.homecare.commerce.dto.CommerceDtos.CreateOrderRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderLineRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderLineResponse;
import com.homecare.commerce.dto.CommerceDtos.OrderResponse;
import com.homecare.commerce.dto.CommerceDtos.OrderReturnResponse;
import com.homecare.commerce.dto.CommerceDtos.ProductInput;
import com.homecare.commerce.dto.CommerceDtos.ProductResponse;
import com.homecare.commerce.entity.DeviceEligibility;
import com.homecare.commerce.entity.ProductType;
import com.homecare.commerce.entity.WarrantyStartTrigger;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class CommerceDtosValidationTest {

    private static ValidatorFactory factory;
    private static Validator validator;
    private static final ObjectMapper objectMapper = new ObjectMapper();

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
    void cascadesValidationIntoOrderLineItemsAndValidatesProductAndOrderConstraints() {
        var invalid = CreateOrderRequest.builder()
                .items(List.of(OrderLineRequest.builder().quantity(0).build()))
                .shippingAddress("123 Nguyen Hue")
                .build();

        var violations = validator.validate(invalid);
        assertThat(violations)
                .extracting(v -> v.getPropertyPath().toString())
                .contains("items[0].productId", "items[0].quantity");

        var emptyItemsOrder = CreateOrderRequest.builder()
                .items(List.of())
                .shippingAddress("123 Nguyen Hue")
                .build();
        assertThat(validator.validate(emptyItemsOrder))
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactly("items");

        var invalidProduct = new ProductInput(
                null, " ", "   ", "AC", "Daikin", ProductType.SMALL_PART,
                -1, -2, null, null, 0L, "INVALID", null, null, null, null, null, null);
        assertThat(validator.validate(invalidProduct))
                .extracting(v -> v.getPropertyPath().toString())
                .contains("sku", "name", "warrantyMonths", "returnWindowDays", "unitPrice", "status");
    }

    @Test
    void preservesFlatJsonContractNullableDefaultsAndEmptyCollections() {
        UUID pid = UUID.randomUUID();
        ProductInput deserializedInput = objectMapper.readValue(
                "{\"sku\":\"SKU-1\",\"name\":\"Filter\",\"productType\":\"SMALL_PART\"}",
                ProductInput.class);
        assertThat(deserializedInput.sku()).isEqualTo("SKU-1");
        assertThat(deserializedInput.productType()).isEqualTo(ProductType.SMALL_PART);
        assertThat(deserializedInput.installable()).isNull();
        assertThat(deserializedInput.deviceEligibility()).isNull();
        assertThat(deserializedInput.warrantyStartTrigger()).isNull();

        CreateOrderRequest deserializedOrder = objectMapper.readValue(
                "{\"items\":[{\"productId\":\"" + pid + "\",\"quantity\":2}],\"shippingAddress\":null}",
                CreateOrderRequest.class);
        assertThat(deserializedOrder.items()).hasSize(1);
        assertThat(deserializedOrder.items().getFirst().acknowledgeUnknownCompatibility()).isNull();
        assertThat(deserializedOrder.shippingAddress()).isNull();
        assertThat(deserializedOrder.installConsentAccepted()).isNull();

        UUID orderId = UUID.randomUUID();
        UUID lineId = UUID.randomUUID();
        UUID merchantId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-07T00:00:00Z");
        OrderResponse orderResponse = OrderResponse.builder()
                .id(orderId)
                .buyerProfileId("buyer-1")
                .buyerName("Buyer")
                .merchantId(merchantId)
                .shippingAddress("Addr")
                .totalAmount(100_000L)
                .status("CONFIRMED")
                .paymentStatus("PAID")
                .quoteExpiresAt(now)
                .version(1L)
                .createdAt(now)
                .updatedAt(now)
                .lines(List.of(OrderLineResponse.builder()
                        .id(lineId)
                        .productId(pid)
                        .productName("Part")
                        .quantity(1)
                        .unitPrice(100_000L)
                        .lineTotal(100_000L)
                        .fulfillmentStatus("DELIVERED")
                        .deliveredQuantity(1)
                        .deliveredUnitKeys(List.of())
                        .compatibilityAcknowledged(false)
                        .build()))
                .paymentAttempts(List.of())
                .installAmount(0L)
                .installConsentAccepted(false)
                .installProductReady(false)
                .build();
        String json = objectMapper.writeValueAsString(orderResponse);
        assertThat(json)
                .contains("\"buyerProfileId\":\"buyer-1\"")
                .contains("\"deliveredUnitKeys\":[]")
                .contains("\"installConsentAccepted\":false")
                .contains("\"installOrderLineId\":null");

        ProductResponse productResp = ProductResponse.builder()
                .id(pid)
                .merchantId(merchantId)
                .merchantName("Merchant")
                .sku("SKU-1")
                .name("Filter")
                .category("AC")
                .brand("Daikin")
                .productType("SMALL_PART")
                .warrantyMonths(6)
                .returnWindowDays(7)
                .description("Desc")
                .unitPrice(100_000L)
                .availableQty(5)
                .reservedQty(0)
                .status("ACTIVE")
                .deviceEligibility(DeviceEligibility.NONE.name())
                .warrantyStartTrigger(WarrantyStartTrigger.DELIVERY_DATE.name())
                .installable(false)
                .build();
        assertThat(objectMapper.writeValueAsString(productResp))
                .contains("\"deviceEligibility\":\"NONE\"")
                .contains("\"warrantyStartTrigger\":\"DELIVERY_DATE\"")
                .contains("\"installable\":false");

        OrderReturnResponse returnResp = OrderReturnResponse.builder()
                .id(UUID.randomUUID())
                .orderId(orderId)
                .orderLineId(lineId)
                .productId(pid)
                .productName("Filter")
                .buyerProfileId("buyer-1")
                .buyerName("Buyer")
                .organizationId(merchantId)
                .returnType("REFUND")
                .quantity(1)
                .reason("Broken")
                .status("REQUESTED")
                .createdAt(now)
                .version(0L)
                .unitKeys(List.of())
                .build();
        assertThat(objectMapper.writeValueAsString(returnResp))
                .contains("\"unitKeys\":[]")
                .contains("\"version\":0");
    }
}
