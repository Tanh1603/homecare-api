package com.homecare.commerce.service;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.homecare.commerce.entity.CommerceProcessedEventEntity;
import com.homecare.commerce.entity.MerchantEntity;
import com.homecare.commerce.repository.CommerceProcessedEventRepository;
import com.homecare.commerce.repository.MerchantRepository;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.event.DomainEventContracts;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
public class CommerceOrganizationConsumer {

    private static final Logger log = LoggerFactory.getLogger(CommerceOrganizationConsumer.class);
    public static final String QUEUE = "commerce.organization.events.q";

    private final MerchantRepository merchantRepository;
    private final CommerceProcessedEventRepository processedEventRepository;
    private final ObjectMapper objectMapper;

    @RabbitListener(queues = QUEUE)
    @Transactional
    public void onOrganizationEvent(String payloadJson) {
        try {
            Map<String, Object> envelope = objectMapper.readValue(payloadJson, Map.class);
            String eventIdStr = str(envelope.get(DomainEventContracts.FIELD_EVENT_ID));
            String eventType = str(envelope.get(DomainEventContracts.FIELD_EVENT_TYPE));
            if (eventIdStr == null || eventType == null) {
                return;
            }
            UUID eventId = UUID.fromString(eventIdStr);
            if (processedEventRepository.existsById(eventId)) {
                log.debug("Skipping already processed organization event {} ({})", eventId, eventType);
                return;
            }

            Object dataObj = envelope.get(DomainEventContracts.FIELD_DATA);
            if (!(dataObj instanceof Map<?, ?> data)) {
                return;
            }
            String orgIdStr = str(data.get("organizationId"));
            if (orgIdStr == null) {
                return;
            }
            UUID orgId = UUID.fromString(orgIdStr);
            Instant occurredAt = parseInstant(envelope.get(DomainEventContracts.FIELD_OCCURRED_AT));

            switch (eventType) {
                case DomainEventContracts.ORG_APPROVED -> handleApproved(orgId, data, occurredAt);
                case DomainEventContracts.ORG_UPDATED -> handleUpdated(orgId, data, occurredAt);
                case DomainEventContracts.ORG_SUSPENDED -> handleSuspended(orgId, occurredAt, EntityStatus.INACTIVE.name());
                case DomainEventContracts.ORG_BANNED -> handleSuspended(orgId, occurredAt, "BANNED");
                default -> {
                }
            }

            processedEventRepository.save(CommerceProcessedEventEntity.builder()
                    .eventId(eventId)
                    .eventType(eventType)
                    .processedAt(Instant.now())
                    .build());
        } catch (Exception ex) {
            log.error("Failed processing commerce organization event: {}", ex.getMessage(), ex);
            throw new IllegalStateException("Failed processing commerce organization event", ex);
        }
    }

    private void handleApproved(UUID orgId, Map<?, ?> data, Instant occurredAt) {
        String type = str(data.get("type"));
        if (!"COMMERCE".equalsIgnoreCase(type) && !"BOTH".equalsIgnoreCase(type)) {
            return;
        }
        boolean appealRestored = Boolean.TRUE.equals(data.get("appealRestored"))
                || "true".equalsIgnoreCase(str(data.get("appealRestored")));
        var existing = merchantRepository.findByOrganizationId(orgId);
        if (existing.isPresent()) {
            MerchantEntity merchant = existing.get();
            if (isStaleEvent(merchant, occurredAt)) {
                return;
            }
            if ("BANNED".equalsIgnoreCase(merchant.getStatus()) && !appealRestored) {
                log.warn("Ignoring non-appeal approval event for BANNED merchant organizationId={}", orgId);
                return;
            }
            // Re-approval after suspension or verified appeal restoration reactivates the store.
            merchant.setStatus(EntityStatus.ACTIVE.name());
            if (occurredAt != null) {
                merchant.setLastLifecycleEventAt(occurredAt);
            }
            merchantRepository.save(merchant);
            return;
        }
        String name = str(data.get("name"));
        String city = str(data.get("city"));
        String ownerUserId = str(data.get("ownerUserId"));

        merchantRepository.save(MerchantEntity.builder()
                .id(orgId)
                .organizationId(orgId)
                .ownerProfileId(ownerUserId != null ? ownerUserId : "organization-owner")
                .name(name != null ? name : "HomeCare Merchant")
                .city(city != null ? city : "TP. Hồ Chí Minh")
                .ratingAvg(0.0)
                .status(EntityStatus.ACTIVE.name())
                .lastLifecycleEventAt(occurredAt)
                .build());
        log.info("Initialized ACTIVE MerchantEntity for approved organizationId={} type={}", orgId, type);
    }

    private void handleUpdated(UUID orgId, Map<?, ?> data, Instant occurredAt) {
        String type = str(data.get("type"));
        if ("SERVICE".equalsIgnoreCase(type)) {
            return;
        }
        var existing = merchantRepository.findByOrganizationId(orgId);
        if (existing.isEmpty() && ("COMMERCE".equalsIgnoreCase(type) || "BOTH".equalsIgnoreCase(type))) {
            handleApproved(orgId, data, occurredAt);
            return;
        }
        existing.ifPresent(merchant -> {
            if (isStaleEvent(merchant, occurredAt)) {
                return;
            }
            String name = str(data.get("name"));
            String city = str(data.get("city"));
            if (name != null && !name.isBlank()) merchant.setName(name);
            if (city != null && !city.isBlank()) merchant.setCity(city);
            if (occurredAt != null) {
                merchant.setLastLifecycleEventAt(occurredAt);
            }
            merchantRepository.save(merchant);
            log.info("Updated MerchantEntity projection for organizationId={}", orgId);
        });
    }

    private void handleSuspended(UUID orgId, Instant occurredAt, String targetStatus) {
        merchantRepository.findByOrganizationId(orgId).ifPresent(merchant -> {
            if (isStaleEvent(merchant, occurredAt)) {
                return;
            }
            if ("BANNED".equalsIgnoreCase(merchant.getStatus()) && EntityStatus.INACTIVE.name().equals(targetStatus)) {
                return;
            }
            merchant.setStatus(targetStatus);
            if (occurredAt != null) {
                merchant.setLastLifecycleEventAt(occurredAt);
            }
            merchantRepository.save(merchant);
            log.info("Set MerchantEntity status={} for organizationId={}", targetStatus, orgId);
        });
    }

    private static boolean isStaleEvent(MerchantEntity merchant, Instant occurredAt) {
        return merchant.getLastLifecycleEventAt() != null
                && occurredAt != null
                && occurredAt.isBefore(merchant.getLastLifecycleEventAt());
    }

    private static Instant parseInstant(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            return Instant.parse(String.valueOf(raw).trim());
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String str(Object obj) {
        return obj == null ? null : String.valueOf(obj);
    }
}
