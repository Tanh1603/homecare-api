package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homecare.common.event.DomainEventContracts;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.organization.entity.ProviderOutboxEventEntity;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.organization.service.OrganizationDomainService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

class ProviderOutboxPublisherTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-04T12:00:00Z");

    @Test
    void enqueueOfferingDeactivatedEventsCachesRecipientsPerProvider() {
        ProviderOutboxEventRepository outboxRepository = mock(ProviderOutboxEventRepository.class);
        OrganizationDomainService organizationDomainService = mock(OrganizationDomainService.class);
        ProviderOutboxPublisher publisher = new ProviderOutboxPublisher(
                outboxRepository, organizationDomainService, new ObjectMapper());

        UUID providerId = UUID.randomUUID();
        when(organizationDomainService.listActiveServiceManagerProfileIds(providerId))
                .thenReturn(List.of("owner-1", "admin-1"));

        List<ServiceOffering> offerings = List.of(
                ServiceOffering.builder()
                        .id(UUID.randomUUID())
                        .providerId(providerId)
                        .name("Vệ sinh AC")
                        .category("AC_CLEANING")
                        .build(),
                ServiceOffering.builder()
                        .id(UUID.randomUUID())
                        .providerId(providerId)
                        .name("Bơm gas AC")
                        .category("AC_CLEANING")
                        .build());

        publisher.enqueueOfferingDeactivatedEvents(offerings, "DYNAMIC_FIELD_POLICY_CHANGED", 3, FIXED_NOW);

        verify(organizationDomainService, times(1)).listActiveServiceManagerProfileIds(providerId);

        ArgumentCaptor<ProviderOutboxEventEntity> captor = ArgumentCaptor.forClass(ProviderOutboxEventEntity.class);
        verify(outboxRepository, times(2)).save(captor.capture());
        assertThat(captor.getAllValues()).allSatisfy(event -> {
            assertThat(event.getEventType()).isEqualTo(DomainEventContracts.OFFERING_DEACTIVATED);
            assertThat(event.getPayloadJson()).contains("owner-1", "admin-1", "\"policyVersion\":3");
        });
    }
}
