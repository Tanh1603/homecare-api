package com.homecare.commerce.service;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.homecare.commerce.entity.CommerceProcessedEventEntity;
import com.homecare.commerce.repository.CommerceProcessedEventRepository;
import com.homecare.commerce.service.CommerceDomainService.ReleaseOutcome;
import com.homecare.commerce.service.CommerceDomainService.ReleasePartsCommand;
import com.homecare.commerce.service.CommerceDomainService.ReleasePartsResult;
import com.homecare.common.event.DomainEventContracts;

import lombok.RequiredArgsConstructor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Idempotent compensation consumer for parts claim releases queued when Booking
 * transaction rollback compensation could not reach Commerce synchronously.
 */
@Component
@RequiredArgsConstructor
public class CommercePartsClaimRecoveryConsumer {

    private static final Logger log = LoggerFactory.getLogger(CommercePartsClaimRecoveryConsumer.class);
    public static final String QUEUE = "commerce.parts.claim.recovery.q";

    private final CommerceDomainService commerceDomainService;
    private final CommerceProcessedEventRepository processedEventRepository;
    private final ObjectMapper objectMapper;

    @RabbitListener(queues = QUEUE)
    @Transactional
    public void onPartsClaimReleaseRetry(String payloadJson) {
        try {
            Map<?, ?> envelope = objectMapper.readValue(payloadJson, Map.class);
            String eventIdRaw = str(envelope.get(DomainEventContracts.FIELD_EVENT_ID));
            String eventType = str(envelope.get(DomainEventContracts.FIELD_EVENT_TYPE));
            if (eventIdRaw == null || !DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY.equals(eventType)) {
                throw new AmqpRejectAndDontRequeueException("Malformed parts claim recovery event envelope.");
            }
            UUID eventId = parseUuidStrict(eventIdRaw, "eventId");
            if (processedEventRepository.existsById(eventId)) {
                return;
            }

            Object dataObj = envelope.get(DomainEventContracts.FIELD_DATA);
            if (!(dataObj instanceof Map<?, ?> data)) {
                throw new AmqpRejectAndDontRequeueException("Missing parts claim recovery event data payload.");
            }
            String orderLineIdRaw = str(data.get("orderLineId"));
            String claimOperationId = str(data.get("claimOperationId"));
            if (orderLineIdRaw == null || claimOperationId == null) {
                throw new AmqpRejectAndDontRequeueException(
                        "Missing orderLineId or claimOperationId in parts claim recovery event " + eventId);
            }
            UUID orderLineId = parseUuidStrict(orderLineIdRaw, "orderLineId");
            String reason = str(data.get("reason"));
            String attemptToken = str(data.get("attemptToken"));

            ReleasePartsResult released = commerceDomainService.releasePartsOrderLine(ReleasePartsCommand.builder()
                    .orderLineId(orderLineId)
                    .claimOperationId(claimOperationId)
                    .reason(reason != null ? reason : "BOOKING_TX_FAILED")
                    .expectedAttemptToken(attemptToken)
                    .build());
            ReleaseOutcome outcome = released.outcome();
            log.info("Processed parts claim recovery event {} op={} attempt={} outcome={} released={} reason={}",
                    eventId, claimOperationId, attemptToken, outcome, released.released(), released.reason());

            if (outcome == ReleaseOutcome.INVALID_OPERATION) {
                throw new AmqpRejectAndDontRequeueException(
                        "Invalid parts claim recovery op=" + claimOperationId + ": " + released.reason());
            }
            if (outcome == ReleaseOutcome.OPERATION_NOT_FOUND) {
                throw new IllegalStateException(
                        "Parts claim operation not visible yet for op=" + claimOperationId);
            }

            processedEventRepository.save(CommerceProcessedEventEntity.builder()
                    .eventId(eventId)
                    .eventType(eventType)
                    .processedAt(Instant.now())
                    .build());
        } catch (AmqpRejectAndDontRequeueException ex) {
            throw ex;
        } catch (JacksonException ex) {
            throw new AmqpRejectAndDontRequeueException("Malformed JSON in parts claim recovery event.", ex);
        } catch (Exception ex) {
            log.error("Failed processing parts claim recovery event: {}", ex.getMessage(), ex);
            throw new IllegalStateException("Failed processing parts claim recovery event", ex);
        }
    }

    private static UUID parseUuidStrict(String raw, String field) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ex) {
            throw new AmqpRejectAndDontRequeueException("Invalid UUID for " + field + ": " + raw, ex);
        }
    }

    private static String str(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }
}
