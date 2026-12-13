package com.homecare.commerce.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import com.homecare.commerce.entity.CommerceOutboxEventEntity;
import com.homecare.commerce.repository.CommerceOutboxEventRepository;

class RelayConfirmationTest {
    @Test
    void nackMustRetryBeforePublishing() {
        var repo = mock(CommerceOutboxEventRepository.class);
        var broker = mock(RabbitTemplate.class);
        var event = CommerceOutboxEventEntity.builder().status("PENDING").routingKey("event").payloadJson("{}").build();
        when(repo.findPendingDueEvents(any())).thenReturn(List.of(event));
        doAnswer(invocation -> {
            CorrelationData data = invocation.getArgument(3);
            data.getFuture().complete(new CorrelationData.Confirm(event.getRetryCount() > 0, null));
            return null;
        }).when(broker).convertAndSend(anyString(), anyString(), anyString(), any(CorrelationData.class));
        var relay = new CommerceOutboxRelayWorker(repo, broker);
        relay.relayPendingEvents();
        assertThat(event.getStatus()).isEqualTo("PENDING");
        assertThat(event.getRetryCount()).isOne();
        relay.relayPendingEvents();
        assertThat(event.getStatus()).isEqualTo("PUBLISHED");
    }
}
