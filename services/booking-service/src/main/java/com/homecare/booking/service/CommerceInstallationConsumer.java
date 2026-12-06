package com.homecare.booking.service;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;

import com.homecare.booking.dto.BookingDtos.CreateBookingRequest;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.BookingPurpose;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.common.event.DomainEventContracts;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
public class CommerceInstallationConsumer {

    public static final String QUEUE = "booking.commerce.installation.q";

    private final BookingLifecycleService bookingLifecycleService;
    private final BookingRepository bookingRepository;
    private final ObjectMapper objectMapper;

    @RabbitListener(queues = QUEUE)
    public void onDomainEvent(String payloadJson) {
        try {
            Map<String, Object> root = objectMapper.readValue(payloadJson, Map.class);
            String eventType = String.valueOf(root.getOrDefault(DomainEventContracts.FIELD_EVENT_TYPE, ""));
            Map<String, Object> data = root.get(DomainEventContracts.FIELD_DATA) instanceof Map<?, ?> map
                    ? (Map<String, Object>) map
                    : Map.of();
            if ("ORDER_LINE_DELIVERED".equals(eventType) || DomainEventContracts.ORDER_LINE_DELIVERED.equals(eventType)) {
                UUID orderLineId = UUID.fromString(String.valueOf(data.get("orderLineId")));
                Object rawKeys = data.get("unitKeys");
                Instant now = Instant.now();
                if (rawKeys instanceof java.util.List<?> keys && !keys.isEmpty()) {
                    for (Object k : keys) {
                        if (k == null) continue;
                        bookingRepository.findByOrderLineIdAndUnitKeyAndPurpose(
                                        orderLineId, String.valueOf(k), BookingPurpose.INSTALLATION.name())
                                .ifPresent(booking -> {
                                    booking.setProductReady(true);
                                    booking.setUpdatedAt(now);
                                    bookingRepository.save(booking);
                                });
                    }
                }
                bookingRepository.findAllByOrderLineIdAndPurpose(orderLineId, BookingPurpose.INSTALLATION.name())
                        .stream()
                        .filter(b -> b.getUnitKey() == null || !(rawKeys instanceof java.util.List<?> keys && !keys.isEmpty()))
                        .forEach(booking -> {
                            booking.setProductReady(true);
                            booking.setUpdatedAt(now);
                            bookingRepository.save(booking);
                        });
                return;
            }
            if (!"ORDER_INSTALLATION_REQUESTED".equals(eventType)) {
                return;
            }
            UUID orderLineId = UUID.fromString(String.valueOf(data.get("orderLineId")));
            String unitKey = data.get("unitKey") != null && !String.valueOf(data.get("unitKey")).isBlank()
                    ? String.valueOf(data.get("unitKey"))
                    : orderLineId + ":1";
            if (bookingRepository.findByOrderLineIdAndUnitKeyAndPurpose(orderLineId, unitKey, BookingPurpose.INSTALLATION.name()).isPresent()
                    || bookingRepository.findAllByOrderLineIdAndPurpose(orderLineId, BookingPurpose.INSTALLATION.name())
                            .stream().anyMatch(b -> !"CANCELLED".equals(b.getStatus()) && unitKey.equals(b.getUnitKey()))) {
                return;
            }
            UUID serviceOfferingId = UUID.fromString(String.valueOf(data.get("serviceOfferingId")));
            UUID serviceAddressId = UUID.fromString(String.valueOf(data.get("serviceAddressId")));
            UUID targetDeviceId = data.get("targetDeviceId") != null && !String.valueOf(data.get("targetDeviceId")).isBlank()
                    ? UUID.fromString(String.valueOf(data.get("targetDeviceId")))
                    : null;
            String dependencyType = data.get("dependencyType") != null
                    ? String.valueOf(data.get("dependencyType"))
                    : "ORDER_INSTALL";
            String buyerProfileId = String.valueOf(data.get("buyerProfileId"));
            Instant preferredStart = data.get("preferredInstallStart") == null
                    ? Instant.now().plusSeconds(86_400)
                    : Instant.parse(String.valueOf(data.get("preferredInstallStart")));
            var created = bookingLifecycleService.createBooking(
                    buyerProfileId,
                    String.valueOf(data.get("buyerName")),
                    new CreateBookingRequest(
                            serviceOfferingId,
                            targetDeviceId,
                            String.valueOf(data.get("productName")),
                            preferredStart,
                            null,
                            null,
                            "Installation for order " + data.get("orderId"),
                            "INSTALLATION",
                            null,
                            null,
                            serviceAddressId));
            BookingEntity booking = bookingRepository.findById(created.id()).orElseThrow();
            booking.setOrderId(UUID.fromString(String.valueOf(data.get("orderId"))));
            booking.setOrderLineId(orderLineId);
            booking.setUnitKey(unitKey);
            booking.setDependencyType(dependencyType);
            booking.setPurpose(BookingPurpose.INSTALLATION.name());
            booking.setProductReady(false);
            bookingRepository.save(booking);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to create installation booking", ex);
        }
    }
}

@Configuration
class CommerceInstallationRabbitConfiguration {
    @Bean
    Queue commerceInstallationQueue() {
        return new Queue(CommerceInstallationConsumer.QUEUE, true);
    }

    @Bean
    Binding commerceInstallationBinding(Queue commerceInstallationQueue, TopicExchange domainEventsExchange) {
        return BindingBuilder.bind(commerceInstallationQueue)
                .to(domainEventsExchange)
                .with("ORDER_INSTALLATION_REQUESTED");
    }

    @Bean
    Binding commerceInstallationDeliveryBinding(
            Queue commerceInstallationQueue,
            TopicExchange domainEventsExchange) {
        return BindingBuilder.bind(commerceInstallationQueue)
                .to(domainEventsExchange)
                .with(com.homecare.common.event.DomainEventContracts.ORDER_LINE_DELIVERED);
    }
}
