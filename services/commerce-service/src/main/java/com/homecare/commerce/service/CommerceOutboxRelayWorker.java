package com.homecare.commerce.service;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.homecare.commerce.entity.CommerceOutboxEventEntity;
import com.homecare.commerce.repository.CommerceOutboxEventRepository;
import com.homecare.common.domain.EntityStatus;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "homecare.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
public class CommerceOutboxRelayWorker {

    private static final Logger log = LoggerFactory.getLogger(CommerceOutboxRelayWorker.class);
    static final int MAX_RETRIES = 10;

    private final CommerceOutboxEventRepository repository;
    private final RabbitTemplate rabbitTemplate;

    @Scheduled(fixedDelayString = "${homecare.outbox.relay-interval-ms}")
    @Transactional
    public void relayPendingEvents() {
        List<CommerceOutboxEventEntity> pending = repository.findPendingDueEvents(Instant.now());
        if (pending.isEmpty()) {
            return;
        }
        for (CommerceOutboxEventEntity event : pending) {
            try {
                CorrelationData confirmation = new CorrelationData();
                rabbitTemplate.convertAndSend(CommerceDomainService.EXCHANGE, event.getRoutingKey(), event.getPayloadJson(), confirmation);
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
                    log.error("Commerce outbox event {} exhausted {} retries -> DEAD: {}", event.getId(), MAX_RETRIES, e.getMessage());
                } else {
                    event.setNextAttemptAt(Instant.now().plusSeconds(Math.min(300L, nextRetry * 15L)));
                    log.warn("Commerce outbox relay skipped/failed for event {}: {}", event.getId(), e.getMessage());
                }
                repository.save(event);
            }
        }
    }
}
