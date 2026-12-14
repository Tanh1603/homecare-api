package com.homecare.booking.service;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.entity.BookingOutboxEventEntity;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.booking.repository.BookingPartsUsageRepository;
import com.homecare.booking.repository.WorkUpdateRepository;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.event.DomainEventContracts;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@Component
@ConditionalOnProperty(name = "homecare.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
public class BookingOutboxRelayWorker {

    private static final Logger log = LoggerFactory.getLogger(BookingOutboxRelayWorker.class);
    static final int MAX_RETRIES = 10;
    private static final Set<String> RESCHEDULE_EVENTS = Set.of(
            DomainEventContracts.BOOKING_RESCHEDULE_REQUESTED,
            DomainEventContracts.BOOKING_RESCHEDULE_CONFIRMED,
            DomainEventContracts.BOOKING_RESCHEDULE_DECLINED);

    private final BookingOutboxEventRepository repository;
    private final RabbitTemplate rabbitTemplate;
    private final ProviderGrpcClientAdapter providerGrpcClient;
    private final ObjectMapper objectMapper;
    private final BookingPartsUsageRepository partsUsageRepository;
    private final WorkUpdateRepository workUpdateRepository;
    private final TransactionTemplate claimLookup;

    public BookingOutboxRelayWorker(
            BookingOutboxEventRepository repository,
            RabbitTemplate rabbitTemplate,
            ProviderGrpcClientAdapter providerGrpcClient,
            ObjectMapper objectMapper,
            BookingPartsUsageRepository partsUsageRepository,
            WorkUpdateRepository workUpdateRepository,
            PlatformTransactionManager transactions) {
        this.repository = repository;
        this.rabbitTemplate = rabbitTemplate;
        this.providerGrpcClient = providerGrpcClient;
        this.objectMapper = objectMapper;
        this.partsUsageRepository = partsUsageRepository;
        this.workUpdateRepository = workUpdateRepository;
        // An aborted PostgreSQL lookup must not abort the transaction holding the outbox row.
        claimLookup = new TransactionTemplate(transactions);
        claimLookup.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        claimLookup.setReadOnly(true);
    }

    @Scheduled(fixedDelayString = "${homecare.outbox.relay-interval-ms}")
    @Transactional
    public void relayPendingEvents() {
        List<BookingOutboxEventEntity> pending = repository.findPendingDueEvents(Instant.now());
        if (pending.isEmpty()) {
            return;
        }
        for (BookingOutboxEventEntity event : pending) {
            try {
                if (isCommittedPartsClaimRecoveryObsolete(event)) {
                    event.setStatus(EntityStatus.PUBLISHED.name());
                    event.setPublishedAt(Instant.now());
                    repository.save(event);
                    continue;
                }
                String payload = enrichProviderRecipientsIfNeeded(event);
                CorrelationData confirmation = new CorrelationData();
                rabbitTemplate.convertAndSend(BookingLifecycleService.EXCHANGE, event.getRoutingKey(), payload, confirmation);
                var ack = confirmation.getFuture().get(5, TimeUnit.SECONDS);
                if (!ack.ack() || confirmation.getReturned() != null) {
                    throw new IllegalStateException("Broker rejected or returned outbox event");
                }
                event.setStatus(EntityStatus.PUBLISHED.name());
                event.setPublishedAt(Instant.now());
                repository.save(event);
            } catch (Exception e) {
                int nextRetry = event.getRetryCount() + 1;
                event.setRetryCount(nextRetry);
                if (nextRetry >= MAX_RETRIES) {
                    event.setStatus(EntityStatus.DEAD.name());
                    event.setNextAttemptAt(null);
                    log.error("Booking outbox event {} exhausted {} retries -> DEAD: {}", event.getId(), MAX_RETRIES, e.getMessage());
                } else {
                    event.setNextAttemptAt(Instant.now().plusSeconds(Math.min(300L, nextRetry * 15L)));
                    log.warn("Booking outbox relay skipped/failed for event {}: {}", event.getId(), e.getMessage());
                }
                repository.save(event);
            }
        }
    }

    private boolean isCommittedPartsClaimRecoveryObsolete(BookingOutboxEventEntity event) {
        if (!DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY.equals(event.getEventType())) {
            return false;
        }
        JsonNode root = objectMapper.readTree(event.getPayloadJson());
        String opId = root.path(DomainEventContracts.FIELD_DATA).path("claimOperationId").asString("");
        if (opId.isBlank()) {
            throw new IllegalStateException("Missing claim operation id");
        }
        return claimLookup.execute(status -> partsUsageRepository.existsByClaimOperationId(opId)
                || workUpdateRepository.existsByClaimOperationId(opId));
    }

    private String enrichProviderRecipientsIfNeeded(BookingOutboxEventEntity event) {
        if (providerGrpcClient == null
                || objectMapper == null
                || !RESCHEDULE_EVENTS.contains(event.getEventType())) {
            return event.getPayloadJson();
        }
        JsonNode root = objectMapper.readTree(event.getPayloadJson());
        if (!(root instanceof ObjectNode rootObj)) {
            return event.getPayloadJson();
        }
        JsonNode dataNode = rootObj.get(DomainEventContracts.FIELD_DATA);
        if (!(dataNode instanceof ObjectNode dataObj)) {
            return event.getPayloadJson();
        }
        JsonNode existing = dataObj.get("providerRecipientProfileIds");
        if (existing != null && existing.isArray() && !existing.isEmpty()) {
            return event.getPayloadJson();
        }
        boolean customerInitiatedOrResponded = DomainEventContracts.BOOKING_RESCHEDULE_REQUESTED.equals(event.getEventType())
                ? "CUSTOMER".equalsIgnoreCase(textField(dataObj, "pendingRescheduleBy"))
                : "CUSTOMER".equalsIgnoreCase(textField(dataObj, "rescheduleResponder"));
        if (!customerInitiatedOrResponded) {
            return event.getPayloadJson();
        }
        String providerIdRaw = textField(dataObj, "providerId");
        if (providerIdRaw.isBlank()) {
            return event.getPayloadJson();
        }
        List<String> recipients = providerGrpcClient.listProviderNotificationRecipients(UUID.fromString(providerIdRaw));
        if (recipients == null || recipients.isEmpty()) {
            return event.getPayloadJson();
        }
        ArrayNode arr = dataObj.putArray("providerRecipientProfileIds");
        recipients.forEach(arr::add);
        String enriched = objectMapper.writeValueAsString(rootObj);
        event.setPayloadJson(enriched);
        return enriched;
    }

    private static String textField(ObjectNode node, String field) {
        JsonNode child = node.get(field);
        return child == null || child.isNull() ? "" : child.asString("");
    }
}
