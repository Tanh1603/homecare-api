package com.homecare.review.service;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.review.entity.ReviewOutboxEventEntity;
import com.homecare.review.repository.ReviewOutboxEventRepository;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "homecare.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
public class ReviewOutboxRelayWorker {

    private static final Logger log = LoggerFactory.getLogger(ReviewOutboxRelayWorker.class);
    static final int MAX_RETRIES = 10;

    private final ReviewOutboxEventRepository repository;
    private final ObjectProvider<RabbitTemplate> rabbitTemplateProvider;

    @Scheduled(fixedDelayString = "${homecare.outbox.relay-interval-ms:1000}")
    @Transactional
    public void relayPendingEvents() {
        RabbitTemplate rabbitTemplate = rabbitTemplateProvider.getIfAvailable();
        if (rabbitTemplate == null) {
            return;
        }
        List<ReviewOutboxEventEntity> pending = repository.findPendingDueEvents(Instant.now());
        if (pending.isEmpty()) {
            return;
        }
        for (ReviewOutboxEventEntity event : pending) {
            try {
                CorrelationData confirmation = new CorrelationData(event.getId().toString());
                rabbitTemplate.convertAndSend(
                        DomainEventContracts.EXCHANGE,
                        event.getRoutingKey(),
                        event.getPayloadJson(),
                        confirmation);
                var ack = confirmation.getFuture().get(5, TimeUnit.SECONDS);
                if (!ack.ack() || confirmation.getReturned() != null) {
                    throw new IllegalStateException("Broker rejected or returned review outbox event");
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
                    log.error("Review outbox event {} exhausted {} retries -> DEAD: {}",
                            event.getId(), MAX_RETRIES, e.getMessage());
                } else {
                    event.setNextAttemptAt(Instant.now().plusSeconds(Math.min(300L, nextRetry * 15L)));
                    log.warn("Review outbox relay failed for event {} (retry {}/{}): {}",
                            event.getId(), nextRetry, MAX_RETRIES, e.getMessage());
                }
                repository.save(event);
            }
        }
    }
}
