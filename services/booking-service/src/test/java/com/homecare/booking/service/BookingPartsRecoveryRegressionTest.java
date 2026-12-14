package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.homecare.booking.client.CommerceGrpcClientAdapter;
import com.homecare.booking.client.CommerceGrpcClientAdapter.ClaimPartsRpcCommand;
import com.homecare.booking.client.CommerceGrpcClientAdapter.ReleasePartsRpcCommand;
import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.dto.BookingDtos.CreateWorkUpdateRequest;
import com.homecare.booking.dto.PartsDtos.RecordPartsUsageRequest;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.BookingOutboxEventEntity;
import com.homecare.booking.entity.BookingStatus;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.booking.repository.BookingPartsUsageRepository;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.booking.repository.WorkUpdateRepository;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.EtagSupport;
import com.homecare.commerce.v1.ClaimPartsOrderLineResponse;
import com.homecare.commerce.v1.ReleasePartsOrderLineResponse;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@ActiveProfiles("test")
class BookingPartsRecoveryRegressionTest {

    @Autowired BookingPartsService partsService;
    @Autowired BookingLifecycleService lifecycleService;
    @Autowired BookingRepository bookingRepository;
    @Autowired BookingPartsUsageRepository partsUsageRepository;
    @Autowired WorkUpdateRepository workUpdateRepository;
    @Autowired BookingOutboxEventRepository outboxEventRepository;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired ObjectMapper objectMapper;

    @MockitoBean ProviderGrpcClientAdapter providerGrpcClient;
    @MockitoBean HouseholdVerificationClient householdVerificationClient;
    @MockitoBean CommerceGrpcClientAdapter commerceGrpcClient;

    private ActorContext techActor;

    @BeforeEach
    void setup() {
        outboxEventRepository.deleteAll();
        MarketplaceBookingTestFixtures.stubSavedAddressAndCoverage(householdVerificationClient, providerGrpcClient);
        techActor = new ActorContext(
                "tech-rec-1", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_TECHNICIAN), Set.of(), Set.of(), Set.of());
    }

    private BookingEntity saveActiveBooking(UUID deviceId) {
        return bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID())
                .requesterProfileId("cust-rec-1")
                .serviceId(UUID.randomUUID())
                .serviceName("Thay bo mạch")
                .deviceId(deviceId)
                .providerId(UUID.randomUUID())
                .assignedTechnicianProfileId("tech-rec-1")
                .preferredStart(Instant.now().plus(1, ChronoUnit.HOURS))
                .preferredEnd(Instant.now().plus(3, ChronoUnit.HOURS))
                .address("123 Nguyễn Trãi")
                .status(BookingStatus.IN_PROGRESS.name())
                .allocationStatus("ALLOCATED")
                .quotedPrice(450_000L)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build());
    }

    @Test
    void recordPartsUsageUsesDeterministicOperationIdAndCompensatesTimeoutAndCommitRollback() {
        UUID deviceId = UUID.randomUUID();
        UUID orderLineId = UUID.randomUUID();
        BookingEntity booking = saveActiveBooking(deviceId);
        String idemKey = "parts-timeout-retry-key-0001";

        // 1. Commerce commits claim internally, then gRPC times out -> immediate release + outbox backup queued with attemptToken
        when(commerceGrpcClient.claimPartsOrderLine(any(ClaimPartsRpcCommand.class)))
                .thenThrow(new StatusRuntimeException(Status.DEADLINE_EXCEEDED));
        when(commerceGrpcClient.releasePartsOrderLine(any(ReleasePartsRpcCommand.class)))
                .thenReturn(ReleasePartsOrderLineResponse.newBuilder()
                        .setReleased(false).setOutcome("OPERATION_NOT_FOUND").setReason("not found").build());

        assertThatThrownBy(() -> partsService.recordPartsUsage(
                techActor, booking.getId(),
                RecordPartsUsageRequest.builder()
                        .orderLineId(orderLineId).partName("Bo mạch").partCode("PCB-1")
                        .quantity(1).partSource("PROVIDER_SUPPLIER").unitPrice(200_000L)
                        .partsWarrantyStatus("NONE").build(),
                idemKey))
                .isInstanceOf(StatusRuntimeException.class);

        ArgumentCaptor<ClaimPartsRpcCommand> claimCaptor = ArgumentCaptor.forClass(ClaimPartsRpcCommand.class);
        ArgumentCaptor<ReleasePartsRpcCommand> releaseCaptor = ArgumentCaptor.forClass(ReleasePartsRpcCommand.class);
        verify(commerceGrpcClient).claimPartsOrderLine(claimCaptor.capture());
        ClaimPartsRpcCommand firstClaim = claimCaptor.getValue();
        String firstOpId = firstClaim.claimOperationId();
        String firstAttemptToken = firstClaim.attemptToken();
        assertThat(firstClaim.orderLineId()).isEqualTo(orderLineId);
        assertThat(firstAttemptToken).isNotBlank();

        verify(commerceGrpcClient).releasePartsOrderLine(releaseCaptor.capture());
        assertThat(releaseCaptor.getValue().orderLineId()).isEqualTo(orderLineId);
        assertThat(releaseCaptor.getValue().claimOperationId()).isEqualTo(firstOpId);
        assertThat(releaseCaptor.getValue().reason()).isEqualTo("BOOKING_TX_FAILED");
        assertThat(releaseCaptor.getValue().expectedAttemptToken()).isEqualTo(firstAttemptToken);
        assertThat(outboxEventRepository.findAll())
                .anySatisfy(e -> {
                    assertThat(e.getEventType()).isEqualTo(DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY);
                    assertThat(e.getStatus()).isEqualTo(EntityStatus.PENDING.name());
                    assertThat(e.getPayloadJson()).contains(firstOpId).contains(firstAttemptToken);
                });

        // 2. Retry with same Idempotency-Key reuses claimOperationId with a distinct attemptToken
        outboxEventRepository.deleteAll();
        when(commerceGrpcClient.claimPartsOrderLine(any(ClaimPartsRpcCommand.class)))
                .thenReturn(ClaimPartsOrderLineResponse.newBuilder()
                        .setClaimed(true).setProductName("Bo mạch").setProductSku("PCB-1").setRemainingQuantity(0).build());

        TransactionTemplate outerTx = new TransactionTemplate(transactionManager);
        outerTx.executeWithoutResult(status -> {
            partsService.recordPartsUsage(
                    techActor, booking.getId(),
                    RecordPartsUsageRequest.builder()
                            .orderLineId(orderLineId).partName("Bo mạch").partCode("PCB-1")
                            .quantity(1).partSource("PROVIDER_SUPPLIER").unitPrice(200_000L)
                            .partsWarrantyStatus("NONE").build(),
                    idemKey);
            status.setRollbackOnly();
        });

        verify(commerceGrpcClient, times(2)).claimPartsOrderLine(claimCaptor.capture());
        ClaimPartsRpcCommand secondClaim = claimCaptor.getAllValues().getLast();
        String secondAttemptToken = secondClaim.attemptToken();
        assertThat(secondClaim.claimOperationId()).isEqualTo(firstOpId);
        assertThat(firstAttemptToken).startsWith("v1:");
        assertThat(secondAttemptToken).startsWith("v1:").isGreaterThan(firstAttemptToken);

        verify(commerceGrpcClient, times(2)).releasePartsOrderLine(releaseCaptor.capture());
        assertThat(releaseCaptor.getAllValues().getLast().claimOperationId()).isEqualTo(firstOpId);
        assertThat(releaseCaptor.getAllValues().getLast().expectedAttemptToken()).isEqualTo(secondAttemptToken);
        assertThat(partsUsageRepository.findByBookingIdAndIdempotencyKey(booking.getId(), idemKey)).isEmpty();
    }

    @Test
    void staleAttemptReleaseResponseDoesNotQueueDuplicateRecoveryOutbox() {
        UUID deviceId = UUID.randomUUID();
        UUID orderLineId = UUID.randomUUID();
        BookingEntity booking = saveActiveBooking(deviceId);
        String idemKey = "parts-stale-fence-key-0003";

        when(commerceGrpcClient.claimPartsOrderLine(any(ClaimPartsRpcCommand.class)))
                .thenThrow(new StatusRuntimeException(Status.DEADLINE_EXCEEDED));
        when(commerceGrpcClient.releasePartsOrderLine(any(ReleasePartsRpcCommand.class)))
                .thenReturn(ReleasePartsOrderLineResponse.newBuilder()
                        .setReleased(false).setOutcome("STALE_ATTEMPT").setReason("STALE_ATTEMPT").build());

        assertThatThrownBy(() -> partsService.recordPartsUsage(
                techActor, booking.getId(),
                RecordPartsUsageRequest.builder()
                        .orderLineId(orderLineId).partName("Bo mạch").partCode("PCB-1")
                        .quantity(1).partSource("PROVIDER_SUPPLIER").unitPrice(200_000L)
                        .partsWarrantyStatus("NONE").build(),
                idemKey))
                .isInstanceOf(StatusRuntimeException.class);

        assertThat(outboxEventRepository.findByStatusOrderByCreatedAtAsc(EntityStatus.PENDING.name())).isEmpty();
    }

    @Test
    void partsLookupFailureNeverPublishesRelease() {
        var events = mock(BookingOutboxEventRepository.class);
        var usage = mock(BookingPartsUsageRepository.class);
        var broker = mock(RabbitTemplate.class);
        var event = BookingOutboxEventEntity.builder()
                .id(UUID.randomUUID()).status("PENDING").retryCount(0)
                .eventType(DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY)
                .routingKey(DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY)
                .payloadJson("""
                        {"data":{"claimOperationId":"used"}}
                        """).build();
        when(events.findPendingDueEvents(any())).thenReturn(List.of(event));
        when(usage.existsByClaimOperationId("used")).thenThrow(new IllegalStateException("read timeout")).thenReturn(true);
        var worker = new BookingOutboxRelayWorker(events, broker, providerGrpcClient, objectMapper, usage, workUpdateRepository, transactionManager);
        worker.relayPendingEvents();
        assertThat(event.getStatus()).isEqualTo("PENDING");
        assertThat(event.getRetryCount()).isEqualTo(1);
        assertThat(event.getNextAttemptAt()).isNotNull();
        worker.relayPendingEvents();
        assertThat(event.getStatus()).isEqualTo("PUBLISHED");
        verify(broker, never()).convertAndSend(anyString(), anyString(), anyString(), ArgumentMatchers.any(CorrelationData.class));
    }

    @Test
    void outboxRelaySkipsReleaseRetryWhenRetryCommittedClaimAndPublishesWhenUncommitted() {
        UUID deviceId = UUID.randomUUID();
        UUID committedLine = UUID.randomUUID();
        BookingEntity booking = saveActiveBooking(deviceId);
        String idemKey = "parts-retry-wins-key-0002";

        // Attempt 1 claim succeeds, Booking commit fails AND immediate release fails -> outbox row saved
        when(commerceGrpcClient.claimPartsOrderLine(any(ClaimPartsRpcCommand.class)))
                .thenReturn(ClaimPartsOrderLineResponse.newBuilder()
                        .setClaimed(true).setProductName("Quạt dàn lạnh").setProductSku("FAN-2").setRemainingQuantity(1).build());
        when(commerceGrpcClient.releasePartsOrderLine(any(ReleasePartsRpcCommand.class)))
                .thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            partsService.recordPartsUsage(
                    techActor, booking.getId(),
                    RecordPartsUsageRequest.builder()
                            .orderLineId(committedLine).partName("Quạt").partCode("FAN-2")
                            .quantity(1).partSource("PROVIDER_SUPPLIER").unitPrice(120_000L)
                            .partsWarrantyStatus("NONE").build(),
                    idemKey);
            status.setRollbackOnly();
        });

        assertThat(outboxEventRepository.findByStatusOrderByCreatedAtAsc(EntityStatus.PENDING.name())).hasSize(1);

        // Retry with same Idempotency-Key now commits cleanly
        var saved = partsService.recordPartsUsage(
                techActor, booking.getId(),
                RecordPartsUsageRequest.builder()
                        .orderLineId(committedLine).partName("Quạt").partCode("FAN-2")
                        .quantity(1).partSource("PROVIDER_SUPPLIER").unitPrice(120_000L)
                        .partsWarrantyStatus("NONE").build(),
                idemKey);
        assertThat(partsUsageRepository.findById(saved.id()).orElseThrow().getClaimOperationId()).isNotBlank();

        // Relay worker sees claimOperationId already committed in Booking DB -> marks PUBLISHED without messaging RabbitMQ
        RabbitTemplate rabbitMock = mock(RabbitTemplate.class);
        BookingOutboxRelayWorker worker = new BookingOutboxRelayWorker(
                outboxEventRepository, rabbitMock, providerGrpcClient, objectMapper,
                partsUsageRepository, workUpdateRepository, transactionManager);
        worker.relayPendingEvents();

        verify(rabbitMock, never()).convertAndSend(anyString(), eq(DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY), anyString(), ArgumentMatchers.any(CorrelationData.class));
        assertThat(outboxEventRepository.findByStatusOrderByCreatedAtAsc(EntityStatus.PENDING.name())).isEmpty();
    }

    @Test
    void appendWorkUpdateMaintainsStableOperationIdAcrossRetriesAndRecoversOnRollback() {
        UUID deviceId = UUID.randomUUID();
        UUID orderLineId = UUID.randomUUID();
        BookingEntity booking = saveActiveBooking(deviceId);
        String etag = EtagSupport.format(booking.getVersion());

        when(commerceGrpcClient.claimPartsOrderLine(any(ClaimPartsRpcCommand.class)))
                .thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));
        when(commerceGrpcClient.releasePartsOrderLine(any(ReleasePartsRpcCommand.class)))
                .thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));

        assertThatThrownBy(() -> lifecycleService.appendWorkUpdate(
                techActor, booking.getId(), etag,
                CreateWorkUpdateRequest.builder()
                        .kind("NOTE").note("Lắp cảm biến").partSource("HOMECARE_ORDER").partOrderLineId(orderLineId).build(),
                "wu-retry-idem-key-0001"))
                .isInstanceOf(StatusRuntimeException.class);

        ArgumentCaptor<ClaimPartsRpcCommand> opCaptor = ArgumentCaptor.forClass(ClaimPartsRpcCommand.class);
        verify(commerceGrpcClient).claimPartsOrderLine(opCaptor.capture());
        String stableOpId = opCaptor.getValue().claimOperationId();

        // Second attempt with same Idempotency-Key sends exact same claimOperationId
        when(commerceGrpcClient.claimPartsOrderLine(any(ClaimPartsRpcCommand.class)))
                .thenReturn(ClaimPartsOrderLineResponse.newBuilder()
                        .setClaimed(true).setProductName("Cảm biến").setRemainingQuantity(0).build());

        lifecycleService.appendWorkUpdate(
                techActor, booking.getId(), etag,
                CreateWorkUpdateRequest.builder()
                        .kind("NOTE").note("Lắp cảm biến").partSource("HOMECARE_ORDER").partOrderLineId(orderLineId).build(),
                "wu-retry-idem-key-0001");

        verify(commerceGrpcClient, times(2)).claimPartsOrderLine(opCaptor.capture());
        assertThat(opCaptor.getAllValues().getLast().claimOperationId()).isEqualTo(stableOpId);
        assertThat(workUpdateRepository.existsByClaimOperationId(stableOpId)).isTrue();
    }
}
