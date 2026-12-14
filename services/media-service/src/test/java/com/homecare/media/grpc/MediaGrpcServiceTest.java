package com.homecare.media.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import com.homecare.media.dto.MediaDtos.InitUploadRequest;
import com.homecare.media.dto.MediaDtos.InitUploadResponse;
import com.homecare.media.entity.MediaAssetEntity.MediaStatus;
import com.homecare.media.repository.MediaAssetRepository;
import com.homecare.media.repository.MediaProcessedEventRepository;
import com.homecare.media.service.MediaLifecycleService;
import com.homecare.media.v1.AbortReservationRequest;
import com.homecare.media.v1.AbortReservationResponse;
import com.homecare.media.v1.FinalizeAttachmentRequest;
import com.homecare.media.v1.FinalizeAttachmentResponse;
import com.homecare.media.v1.GetMediaBatchRequest;
import com.homecare.media.v1.GetMediaBatchResponse;
import com.homecare.media.v1.GetSignedReadUrlRequest;
import com.homecare.media.v1.GetSignedReadUrlResponse;
import com.homecare.media.v1.IngestDirectUploadRequest;
import com.homecare.media.v1.IngestDirectUploadResponse;
import com.homecare.media.v1.ListStaleReservationsRequest;
import com.homecare.media.v1.ListStaleReservationsResponse;
import com.homecare.media.v1.ReserveMediaRequest;
import com.homecare.media.v1.ReserveMediaResponse;
import com.homecare.media.v1.ResolveReservationRequest;
import com.homecare.media.v1.ResolveReservationResponse;
import io.grpc.stub.StreamObserver;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class MediaGrpcServiceTest {

    @Autowired
    private MediaLifecycleService lifecycleService;

    @Autowired
    private MediaAssetRepository assetRepository;

    @Autowired
    private MediaProcessedEventRepository processedEventRepository;

    @Autowired
    private MediaGrpcService grpcService;

    @BeforeEach
    void clean() {
        assetRepository.deleteAll();
        processedEventRepository.deleteAll();
    }

    @Test
    void reserveFinalizeAbortBatchSignedUrlAndStaleResolutionWork() throws Exception {
        byte[] png = createTinyPng();
        InitUploadResponse init = lifecycleService.initUpload("user-g1", new InitUploadRequest(
                "PRIVATE_IMAGE", "g.png", "image/png", (long) png.length, null));
        lifecycleService.storeLocalFallbackObject(init.bucket(), init.objectKey(), png);
        lifecycleService.confirmUpload(init.mediaId(), "user-g1");

        String reservationId = UUID.randomUUID().toString();
        ReserveMediaResponse reserved = invoke(obs -> grpcService.reserveMedia(
                ReserveMediaRequest.newBuilder()
                        .setReservationId(reservationId)
                        .addMediaIds(init.mediaId().toString())
                        .setUploaderUserId("user-g1")
                        .setExpectedPurpose("PRIVATE_IMAGE")
                        .setOwnerService("booking-service")
                        .setOwnerEntityType("WORK_UPDATE")
                        .setOwnerEntityId("wu-1")
                        .build(),
                obs));
        assertThat(reserved.getItemsCount()).isEqualTo(1);
        assertThat(reserved.getItems(0).getStatus()).isEqualTo("RESERVED");

        // Abort back to VERIFIED
        AbortReservationResponse aborted = invoke(obs -> grpcService.abortReservation(
                AbortReservationRequest.newBuilder()
                        .setReservationId(reservationId)
                        .addMediaIds(init.mediaId().toString())
                        .setReason("validation_failed")
                        .build(),
                obs));
        assertThat(aborted.getRestoredCount()).isEqualTo(1);

        // Re-reserve, expire into RECONCILIATION_REQUIRED, list stale, then resolve COMMITTED
        String res2 = UUID.randomUUID().toString();
        ReserveMediaResponse reserved2 = invoke(obs -> grpcService.reserveMedia(
                ReserveMediaRequest.newBuilder()
                        .setReservationId(res2)
                        .addMediaIds(init.mediaId().toString())
                        .setUploaderUserId("user-g1")
                        .setExpectedPurpose("PRIVATE_IMAGE")
                        .setOwnerService("booking-service")
                        .setOwnerEntityType("WORK_UPDATE")
                        .setOwnerEntityId("wu-2")
                        .build(),
                obs));
        assertThat(reserved2.getItemsCount()).isEqualTo(1);
        assertThat(reserved2.getItems(0).getStatus()).isEqualTo("RESERVED");
        var entity = assetRepository.findById(init.mediaId()).orElseThrow();
        entity.setReservationExpiresAt(Instant.now().minusSeconds(30));
        assetRepository.saveAndFlush(entity);
        lifecycleService.reconcileOrphans(false);

        ListStaleReservationsResponse stale = invoke(obs -> grpcService.listStaleReservations(
                ListStaleReservationsRequest.newBuilder().setOwnerService("booking-service").setLimit(10).build(),
                obs));
        assertThat(stale.getReservationsCount()).isEqualTo(1);
        assertThat(stale.getReservations(0).getReservationId()).isEqualTo(res2);

        ResolveReservationResponse resolved = invoke(obs -> grpcService.resolveReservation(
                ResolveReservationRequest.newBuilder()
                        .setReservationId(res2)
                        .setOutcome("COMMITTED")
                        .setOwnerService("booking-service")
                        .setOwnerEntityType("WORK_UPDATE")
                        .setOwnerEntityId("wu-2")
                        .build(),
                obs));
        assertThat(resolved.getResultingStatus()).isEqualTo(MediaStatus.ATTACHED.name());

        GetMediaBatchResponse batch = invoke(obs -> grpcService.getMediaBatch(
                GetMediaBatchRequest.newBuilder().addMediaIds(init.mediaId().toString()).build(), obs));
        assertThat(batch.getItems(0).getStatus()).isEqualTo("ATTACHED");

        GetSignedReadUrlResponse readUrl = invoke(obs -> grpcService.getSignedReadUrl(
                GetSignedReadUrlRequest.newBuilder().setMediaId(init.mediaId().toString()).setExpiresInSeconds(300).build(),
                obs));
        assertThat(readUrl.getReadUrl()).contains(init.objectKey());

        // FinalizeAttachment idempotently returns 0 already-attached count
        FinalizeAttachmentResponse fin = invoke(obs -> grpcService.finalizeAttachment(
                FinalizeAttachmentRequest.newBuilder()
                        .setReservationId(res2)
                        .addMediaIds(init.mediaId().toString())
                        .build(),
                obs));
        assertThat(fin.getAttachedCount()).isEqualTo(0);

        // IngestDirectUpload bridges multipart uploads with full validation + tracking
        IngestDirectUploadResponse direct = invoke(obs -> grpcService.ingestDirectUpload(
                IngestDirectUploadRequest.newBuilder()
                        .setUploaderUserId("tech-direct")
                        .setPurpose("PRIVATE_IMAGE")
                        .setFileName("direct.png")
                        .setContentType("image/png")
                        .setContent(ByteString.copyFrom(png))
                        .build(),
                obs));
        assertThat(direct.getItem().getStatus()).isEqualTo("VERIFIED");
        assertThat(direct.getItem().getMediaId()).isNotBlank();
    }

    private static <T> T invoke(Consumer<StreamObserver<T>> call) {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        call.accept(new StreamObserver<>() {
            @Override
            public void onNext(T value) {
                result.set(value);
            }

            @Override
            public void onError(Throwable t) {
                error.set(t);
            }

            @Override
            public void onCompleted() {
            }
        });
        if (error.get() != null) {
            throw new RuntimeException(error.get());
        }
        return result.get();
    }

    private static byte[] createTinyPng() throws Exception {
        BufferedImage img = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }
}
