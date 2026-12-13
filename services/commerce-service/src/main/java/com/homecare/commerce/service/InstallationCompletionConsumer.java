package com.homecare.commerce.service;

import java.util.UUID;

import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import com.homecare.common.event.DomainEventContracts;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
public class InstallationCompletionConsumer {
    public static final String QUEUE = "commerce.installation.completed.q";
    private final CommerceDomainService service;
    private final ObjectMapper objectMapper;

    @RabbitListener(queues = QUEUE)
    public void onDomainEvent(String payloadJson) {
        var root = objectMapper.readTree(payloadJson);
        if (!DomainEventContracts.INSTALLATION_COMPLETED.equals(root.path(DomainEventContracts.FIELD_EVENT_TYPE).asString(""))) {
            throw new IllegalArgumentException("Unexpected installation event");
        }
        var data = root.path(DomainEventContracts.FIELD_DATA);
        UUID bookingId = UUID.fromString(data.path("bookingId").asString(""));
        UUID lineId = UUID.fromString(data.path("orderLineId").asString(""));
        var result = service.markInstallationLifecycle(lineId, bookingId, "SERVICE_COMPLETED", "INSTALLATION_COMPLETED");
        if (!result.updated()) {
            throw new IllegalStateException(result.reason());
        }
    }
}
