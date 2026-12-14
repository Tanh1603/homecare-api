package com.homecare.booking.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homecare.booking.entity.BookingOutboxEventEntity;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.booking.service.WorkEvidenceStoragePort.StoredObject;
import com.homecare.common.config.HomecareSecurityProperties;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.grpc.client.MediaInternalClient;
import com.homecare.media.v1.IngestDirectUploadResponse;
import com.homecare.media.v1.ListStaleReservationsResponse;
import com.homecare.media.v1.MediaItemSummary;
import com.homecare.media.v1.ReserveMediaResponse;
import com.homecare.media.v1.StaleReservationInfo;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import com.homecare.booking.config.BookingMediaProperties;

@SpringBootTest
@ActiveProfiles("test")
class BookingMediaIntegrationTest {

    @Autowired
    private BookingOutboxEventRepository outboxRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private HomecareSecurityProperties securityProperties;

    @MockitoBean
    private ProviderGrpcClientAdapter providerGrpcClient;

    @MockitoBean
    private HouseholdVerificationClient householdVerificationClient;

    @Test
    void ingestsDirectUploadReservesAbortsAndReconcilesStaleReservations() {
        MediaInternalClient mockClient = mock(MediaInternalClient.class);
        UUID mediaId = UUID.randomUUID();
        when(mockClient.ingestDirectUpload(anyString(), any(), anyString(), anyString(), anyString(), any()))
                .thenReturn(IngestDirectUploadResponse.newBuilder()
                        .setItem(MediaItemSummary.newBuilder()
                                .setMediaId(mediaId.toString())
                                .setBucket("booking-work-evidence")
                                .setObjectKey("booking_work_evidence/tech-1/" + mediaId + ".png")
                                .build())
                        .build());
        when(mockClient.reserveMedia(any(), anyList(), anyString(), any(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(inv -> ReserveMediaResponse.newBuilder()
                        .setReservationId(inv.getArgument(0).toString())
                        .build());
        when(mockClient.getSignedReadUrl(eq(mediaId), anyInt()))
                .thenReturn("https://supa.signed/read/" + mediaId);

        var mediaProps = new BookingMediaProperties();
        mediaProps.setLocalFallbackEnabled(false);
        BookingMediaAdapter adapter = new BookingMediaAdapter(
                outboxRepository, objectMapper, securityProperties, mediaProps);
        adapter.overrideClientForTest(mockClient);

        UUID bookingId = UUID.randomUUID();
        StoredObject stored = adapter.uploadForUser(
                bookingId, "tech-1", MediaPurpose.PRIVATE_IMAGE.name(),
                "work.png", "image/png", new byte[]{1, 2, 3});
        assertThat(stored.mediaId()).isEqualTo(mediaId);
        assertThat(stored.bucket()).isEqualTo("booking-work-evidence");

        // Reserve & enqueue outbox id == reservationId inside ACID tx
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(s -> adapter.reserveAndEnqueueAttached(
                "tech-1", UUID.randomUUID(), MediaPurpose.PRIVATE_IMAGE.name(),
                "BOOKING_COMPLETION", bookingId, List.of(mediaId), Instant.now()));

        ArgumentCaptor<UUID> resCaptor = ArgumentCaptor.forClass(UUID.class);
        verify(mockClient).reserveMedia(resCaptor.capture(), eq(List.of(mediaId)), eq("tech-1"),
                any(), eq("PRIVATE_IMAGE"), eq("booking-service"),
                eq("BOOKING_COMPLETION"), eq(bookingId.toString()));

        UUID committedResId = resCaptor.getValue();
        BookingOutboxEventEntity outbox = outboxRepository.findById(committedResId).orElseThrow();
        assertThat(outbox.getEventType()).isEqualTo(DomainEventContracts.MEDIA_ATTACHED);
        assertThat(outbox.getStatus()).isEqualTo(EntityStatus.PENDING.name());

        // Signed read URL delegates to media-service for new mediaId and preserves legacy path when mediaId is null
        assertThat(adapter.createSignedUrlForMedia(mediaId, "booking-work-evidence", stored.objectKey(), 300))
                .isEqualTo("https://supa.signed/read/" + mediaId);
        assertThat(adapter.createSignedUrlForMedia(null, "booking-work-evidence", "bookings/legacy/old.jpg", 300))
                .isEqualTo("/api/v1/bookings/work-evidence/local/bookings/legacy/old.jpg");
        assertThat(adapter.createSignedUrlForMedia(null, "booking-work-evidence", "https://cdn.old/proof.jpg", 300))
                .isEqualTo("https://cdn.old/proof.jpg");

        // Rollback sends best-effort abortReservation and writes zero outbox rows
        UUID media2 = UUID.randomUUID();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            adapter.reserveAndEnqueueAttached(
                    "tech-1", UUID.randomUUID(), MediaPurpose.PRIVATE_DOCUMENT.name(),
                    "DISPUTE", UUID.randomUUID(), List.of(media2), Instant.now());
            throw new IllegalStateException("Tx failure");
        })).isInstanceOf(IllegalStateException.class);
        verify(mockClient).abortReservation(any(), eq(List.of(media2)), eq("booking_tx_rolled_back"));

        // Sweeper proves committed vs uncommitted via outbox existence
        UUID unCommittedRes = UUID.randomUUID();
        when(mockClient.listStaleReservations("booking-service", 100)).thenReturn(
                ListStaleReservationsResponse.newBuilder()
                        .addReservations(StaleReservationInfo.newBuilder()
                                .setReservationId(committedResId.toString())
                                .setOwnerEntityType("BOOKING_COMPLETION")
                                .setOwnerEntityId(bookingId.toString())
                                .build())
                        .addReservations(StaleReservationInfo.newBuilder()
                                .setReservationId(unCommittedRes.toString())
                                .setOwnerEntityType("DISPUTE")
                                .setOwnerEntityId("disp-1")
                                .build())
                        .build());

        adapter.reconcileStaleReservations();
        verify(mockClient).resolveReservation(
                committedResId, "COMMITTED", "booking-service", "BOOKING_COMPLETION", bookingId.toString(), List.of());
        verify(mockClient).resolveReservation(
                unCommittedRes, "NOT_COMMITTED", "booking-service", "DISPUTE", "disp-1", List.of());

        // Cross-org gRPC rejection translates cleanly to DomainException
        Mockito.doThrow(new StatusRuntimeException(Status.PERMISSION_DENIED.withDescription("Wrong tenant")))
                .when(mockClient)
                .reserveMedia(any(), anyList(), anyString(), any(), anyString(), anyString(), anyString(), anyString());
        assertThatThrownBy(() -> adapter.reserveRawEvidenceRefs(
                "tech-1", UUID.randomUUID(), MediaPurpose.PRIVATE_DOCUMENT.name(),
                "WARRANTY_CLAIM", UUID.randomUUID(), UUID.randomUUID().toString(), Instant.now()))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("Wrong tenant");
    }
}
