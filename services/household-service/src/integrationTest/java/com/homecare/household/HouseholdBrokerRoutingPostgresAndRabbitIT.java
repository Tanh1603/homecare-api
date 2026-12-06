package com.homecare.household;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.household.client.BookingUsageGrpcClient;
import com.homecare.household.client.ProviderOrgClient;
import com.homecare.household.entity.Warranty;
import com.homecare.household.repository.DeviceRepository;
import com.homecare.household.repository.WarrantyRepository;

import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@Testcontainers
@TestPropertySource(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "homecare.locations.auto-seed-if-empty=false"
})
class HouseholdBrokerRoutingPostgresAndRabbitIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Container
    @ServiceConnection
    static RabbitMQContainer rabbitmq = new RabbitMQContainer("rabbitmq:3.13-alpine");

    @Autowired RabbitTemplate rabbitTemplate;
    @Autowired ObjectMapper objectMapper;
    @Autowired WarrantyRepository warrantyRepository;
    @Autowired DeviceRepository deviceRepository;

    @MockitoBean ProviderOrgClient providerOrgClient;
    @MockitoBean BookingUsageGrpcClient bookingUsageGrpcClient;

    @Test
    void routesDeliveredAndPartialRefundEventsOverRealRabbitMqToPostgres() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID lineId = UUID.randomUUID();
        UUID orgId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        String buyer = "rabbit-buyer-" + UUID.randomUUID();

        Map<String, Object> deliverPayload = Map.of(
                DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString(),
                DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.ORDER_LINE_DELIVERED,
                DomainEventContracts.FIELD_OCCURRED_AT, Instant.now().toString(),
                DomainEventContracts.FIELD_DATA, Map.ofEntries(
                        Map.entry("orderId", orderId.toString()),
                        Map.entry("orderLineId", lineId.toString()),
                        Map.entry("buyerProfileId", buyer),
                        Map.entry("organizationId", orgId.toString()),
                        Map.entry("merchantName", "Rabbit Shop"),
                        Map.entry("productId", productId.toString()),
                        Map.entry("productName", "Máy sưởi gốm"),
                        Map.entry("category", "OTHER"),
                        Map.entry("brand", "Sunhouse"),
                        Map.entry("productType", "SMALL_APPLIANCE"),
                        Map.entry("deviceEligibility", "REQUIRED"),
                        Map.entry("warrantyStartTrigger", "DELIVERY_DATE"),
                        Map.entry("warrantyMonths", 12),
                        Map.entry("quantityDelivered", 2),
                        Map.entry("unitKeys", List.of(lineId + ":1", lineId + ":2"))
                ));
        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.ORDER_LINE_DELIVERED,
                objectMapper.writeValueAsString(deliverPayload));

        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(warrantyRepository.findByUnitKey(lineId + ":1")).isPresent();
            assertThat(warrantyRepository.findByUnitKey(lineId + ":2")).isPresent();
        });

        UUID dev2 = deviceRepository.findByUnitKey(lineId + ":2").orElseThrow().getId();
        warrantyRepository.saveAndFlush(Warranty.builder()
                .id(UUID.randomUUID())
                .deviceId(dev2)
                .ownerProfileId(buyer)
                .organizationId(orgId)
                .orderId(orderId)
                .orderLineId(lineId)
                .warrantyCategory("WORKMANSHIP")
                .warrantyIssuer("PROVIDER")
                .source("BOOKING_WORKMANSHIP")
                .providerName("Thợ A")
                .startsOn(LocalDate.now())
                .endsOn(LocalDate.now().plusDays(30))
                .unitKey("work-" + lineId)
                .status(EntityStatus.ACTIVE.name())
                .build());

        Map<String, Object> refundPayload = Map.of(
                DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString(),
                DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.ORDER_REFUND_SUCCEEDED,
                DomainEventContracts.FIELD_OCCURRED_AT, Instant.now().toString(),
                DomainEventContracts.FIELD_DATA, Map.of(
                        "orderId", orderId.toString(),
                        "orderLineId", lineId.toString(),
                        "quantity", 1,
                        "unitKeys", List.of(lineId + ":2")
                ));
        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.ORDER_REFUND_SUCCEEDED,
                objectMapper.writeValueAsString(refundPayload));

        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(warrantyRepository.findByUnitKey(lineId + ":2").orElseThrow().getValidityStatus())
                        .isEqualTo("REVOKED"));

        assertThat(warrantyRepository.findByUnitKey(lineId + ":1").orElseThrow().getValidityStatus())
                .isEqualTo("ACTIVE");
        assertThat(warrantyRepository.findByUnitKey("work-" + lineId).orElseThrow().getValidityStatus())
                .isEqualTo("ACTIVE");
    }
}
