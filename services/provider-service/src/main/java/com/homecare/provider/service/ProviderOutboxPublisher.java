package com.homecare.provider.service;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.organization.entity.ProviderOutboxEventEntity;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.organization.service.OrganizationDomainService;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class ProviderOutboxPublisher {

    private final ProviderOutboxEventRepository outboxRepository;
    private final OrganizationDomainService organizationDomainService;
    private final ObjectMapper objectMapper;

    public List<String> resolveServiceManagerRecipients(UUID providerId) {
        if (providerId == null) {
            return List.of();
        }
        return organizationDomainService.listActiveServiceManagerProfileIds(providerId);
    }

    public void enqueueOfferingDeactivatedEvents(
            List<ServiceOffering> offerings,
            String reason,
            Integer policyVersion,
            Instant now) {
        if (offerings == null || offerings.isEmpty()) {
            return;
        }
        Map<UUID, List<String>> recipientsByProvider = new HashMap<>();
        for (ServiceOffering offering : offerings) {
            List<String> recipients = recipientsByProvider.computeIfAbsent(
                    offering.getProviderId(),
                    this::resolveServiceManagerRecipients);
            enqueueOfferingDeactivatedEvent(offering, reason, policyVersion, recipients, now);
        }
    }

    public void enqueueOfferingDeactivatedEvent(
            ServiceOffering offering,
            String reason,
            Integer policyVersion,
            List<String> recipients,
            Instant now) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("providerId", offering.getProviderId().toString());
        data.put("serviceOfferingId", offering.getId().toString());
        data.put("serviceName", offering.getName());
        data.put("category", offering.getCategory());
        data.put("reason", reason);
        if (policyVersion != null) {
            data.put("policyVersion", policyVersion);
        }
        if (recipients != null && !recipients.isEmpty()) {
            data.put("recipientProfileIds", recipients);
        }
        enqueueProviderEvent("ServiceOffering", offering.getId(), DomainEventContracts.OFFERING_DEACTIVATED, data, now);
    }

    public void enqueueProviderEvent(
            String aggregateType, UUID aggregateId, String eventType, Map<String, Object> data, Instant now) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString());
        envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, eventType);
        envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
        envelope.put(DomainEventContracts.FIELD_PRODUCER, "provider-service");
        envelope.put(DomainEventContracts.FIELD_DATA, data);
        try {
            outboxRepository.save(ProviderOutboxEventEntity.builder()
                    .id(UUID.randomUUID())
                    .aggregateType(aggregateType)
                    .aggregateId(aggregateId)
                    .eventType(eventType)
                    .routingKey(eventType)
                    .payloadJson(objectMapper.writeValueAsString(envelope))
                    .status(EntityStatus.PENDING.name())
                    .retryCount(0)
                    .nextAttemptAt(now)
                    .createdAt(now)
                    .build());
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize provider domain event " + eventType + ".", ex);
        }
    }
}
