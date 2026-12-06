package com.homecare.booking;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import com.homecare.booking.client.CommerceGrpcClientAdapter;
import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.BookingPurpose;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.common.event.DomainEventContracts;

import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@Testcontainers
class BookingV02BrokerAndPostgresIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Container
    @ServiceConnection
    static RabbitMQContainer rabbitmq = new RabbitMQContainer("rabbitmq:3.13-alpine");

    @Autowired RabbitTemplate rabbitTemplate;
    @Autowired ObjectMapper objectMapper;
    @Autowired BookingRepository bookingRepository;

    @MockitoBean ProviderGrpcClientAdapter providerGrpcClient;
    @MockitoBean HouseholdVerificationClient householdVerificationClient;
    @MockitoBean CommerceGrpcClientAdapter commerceGrpcClient;

    @Test
    void routesDeliveredAndOrgBanEventsThroughRealRabbitMqBroker() throws Exception {
        UUID bookingId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID orderLineId = UUID.randomUUID();
        bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(bookingId)
                .requesterProfileId("rabbit-cust-1")
                .serviceId(UUID.randomUUID())
                .serviceName("Lắp đặt điều hòa")
                .providerId(providerId)
                .orderLineId(orderLineId)
                .unitKey(orderLineId + ":1")
                .purpose(BookingPurpose.INSTALLATION.name())
                .productReady(false)
                .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                .preferredEnd(Instant.now().plus(3, ChronoUnit.HOURS))
                .address("12 Lê Lợi")
                .status("REQUESTED")
                .allocationStatus("UNALLOCATED")
                .quotedPrice(300_000L)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build());

        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.ORDER_LINE_DELIVERED,
                objectMapper.writeValueAsString(Map.of(
                        DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString(),
                        DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.ORDER_LINE_DELIVERED,
                        DomainEventContracts.FIELD_DATA, Map.of(
                                "orderLineId", orderLineId.toString(),
                                "unitKeys", List.of(orderLineId + ":1")))));

        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(bookingRepository.findById(bookingId).orElseThrow().isProductReady()).isTrue());

        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.ORG_BANNED,
                objectMapper.writeValueAsString(Map.of(
                        DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString(),
                        DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.ORG_BANNED,
                        DomainEventContracts.FIELD_DATA, Map.of(
                                "organizationId", providerId.toString(),
                                "providerId", providerId.toString(),
                                "reason", "Policy breach"))));

        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(bookingRepository.findById(bookingId).orElseThrow().getStatus()).isEqualTo("CANCELLED"));
    }
}
