package com.homecare.household.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homecare.common.config.HomecareSecurityProperties;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.grpc.client.MediaInternalClient;
import com.homecare.household.entity.HouseholdOutboxEvent;
import com.homecare.household.repository.HouseholdOutboxEventRepository;
import com.homecare.media.v1.ListStaleReservationsResponse;
import com.homecare.media.v1.ReserveMediaResponse;
import com.homecare.media.v1.StaleReservationInfo;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@ActiveProfiles("test")
class HouseholdMediaIntegrationTest {

    @Autowired
    private HouseholdOutboxEventRepository outboxRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private HomecareSecurityProperties securityProperties;

    @MockitoBean
    private ProviderOrgClient providerOrgClient;

    @MockitoBean
    private BookingUsageGrpcClient bookingUsageGrpcClient;

    @Test
    void reservesEnqueuesOutboxAbortsAndReconcilesWarrantyEvidence() {
        MediaInternalClient mockClient = mock(MediaInternalClient.class);
        when(mockClient.reserveMedia(any(), anyList(), anyString(), any(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(inv -> ReserveMediaResponse.newBuilder()
                        .setReservationId(inv.getArgument(0).toString())
                        .build());

        HouseholdMediaAdapter adapter = new HouseholdMediaAdapter(
                outboxRepository, objectMapper, securityProperties);
        adapter.overrideClientForTest(mockClient);
        ActorContext owner = new ActorContext("cust-1", AccessMode.PERSONAL, null,
                Set.of("CUSTOMER"), Set.of(), Set.of(), Set.of());
        UUID warrantyId = UUID.randomUUID();
        UUID mediaId = UUID.randomUUID();

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(s -> adapter.reserveAndEnqueueWarrantyEvidence(
                owner, null, warrantyId, mediaId, Instant.now()));

        ArgumentCaptor<UUID> resCaptor = ArgumentCaptor.forClass(UUID.class);
        verify(mockClient).reserveMedia(resCaptor.capture(), eq(List.of(mediaId)), eq("cust-1"), eq(null),
                eq(MediaPurpose.PRIVATE_EVIDENCE.name()), eq("household-service"),
                eq("WARRANTY"), eq(warrantyId.toString()));

        UUID committedResId = resCaptor.getValue();
        HouseholdOutboxEvent outbox = outboxRepository.findById(committedResId).orElseThrow();
        assertThat(outbox.getEventType()).isEqualTo(DomainEventContracts.MEDIA_ATTACHED);

        UUID media2 = UUID.randomUUID();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            adapter.reserveAndEnqueueWarrantyEvidence(owner, null, warrantyId, media2, Instant.now());
            throw new IllegalStateException("Tx rollback");
        })).isInstanceOf(IllegalStateException.class);
        verify(mockClient).abortReservation(any(), eq(List.of(media2)), eq("household_tx_rolled_back"));

        UUID unCommitted = UUID.randomUUID();
        when(mockClient.listStaleReservations("household-service", 100)).thenReturn(
                ListStaleReservationsResponse.newBuilder()
                        .addReservations(StaleReservationInfo.newBuilder()
                                .setReservationId(committedResId.toString())
                                .setOwnerEntityType("WARRANTY")
                                .setOwnerEntityId(warrantyId.toString())
                                .build())
                        .addReservations(StaleReservationInfo.newBuilder()
                                .setReservationId(unCommitted.toString())
                                .setOwnerEntityType("WARRANTY")
                                .setOwnerEntityId("w-2")
                                .build())
                        .build());

        adapter.reconcileStaleReservations();
        verify(mockClient).resolveReservation(
                committedResId, "COMMITTED", "household-service", "WARRANTY", warrantyId.toString(), List.of());
        verify(mockClient).resolveReservation(
                unCommitted, "NOT_COMMITTED", "household-service", "WARRANTY", "w-2", List.of());
    }
}
