package com.homecare.media.grpc;

import com.homecare.common.error.DomainException;
import com.homecare.media.dto.MediaDtos.MediaReadUrlResponse;
import com.homecare.media.entity.MediaAssetEntity;
import com.homecare.media.service.MediaLifecycleService;
import com.homecare.media.service.MediaLifecycleService.StaleReservationGroup;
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
import com.homecare.media.v1.MediaInternalServiceGrpc;
import com.homecare.media.v1.MediaItemSummary;
import com.homecare.media.v1.ReleaseMediaRequest;
import com.homecare.media.v1.ReleaseMediaResponse;
import com.homecare.media.v1.ReserveMediaRequest;
import com.homecare.media.v1.ReserveMediaResponse;
import com.homecare.media.v1.ResolveReservationRequest;
import com.homecare.media.v1.ResolveReservationResponse;
import com.homecare.media.v1.StaleReservationInfo;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import net.devh.boot.grpc.server.service.GrpcService;

@GrpcService
@RequiredArgsConstructor
public class MediaGrpcService extends MediaInternalServiceGrpc.MediaInternalServiceImplBase {

    private final MediaLifecycleService lifecycleService;

    @Override
    public void reserveMedia(ReserveMediaRequest request, StreamObserver<ReserveMediaResponse> responseObserver) {
        try {
            UUID reservationId = UUID.fromString(request.getReservationId());
            UUID orgId = request.getOrganizationId().isBlank() ? null : UUID.fromString(request.getOrganizationId());
            List<UUID> mediaIds = request.getMediaIdsList().stream().map(UUID::fromString).toList();
            List<MediaAssetEntity> reserved = lifecycleService.reserveMedia(
                    reservationId,
                    mediaIds,
                    request.getUploaderUserId(),
                    orgId,
                    request.getExpectedPurpose(),
                    request.getOwnerService(),
                    request.getOwnerEntityType(),
                    request.getOwnerEntityId());
            ReserveMediaResponse.Builder builder = ReserveMediaResponse.newBuilder()
                    .setReservationId(reservationId.toString());
            reserved.forEach(item -> builder.addItems(toSummary(item)));
            responseObserver.onNext(builder.build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            responseObserver.onError(toStatusException(ex));
        }
    }

    @Override
    public void finalizeAttachment(
            FinalizeAttachmentRequest request, StreamObserver<FinalizeAttachmentResponse> responseObserver) {
        try {
            UUID reservationId = request.getReservationId().isBlank() ? null : UUID.fromString(request.getReservationId());
            List<UUID> mediaIds = request.getMediaIdsList().stream().map(UUID::fromString).toList();
            List<UUID> replaced = request.getReplacedMediaIdsList().stream().map(UUID::fromString).toList();
            int[] counts = lifecycleService.finalizeAttachment(
                    null, null, reservationId, mediaIds,
                    request.getOwnerService(), request.getOwnerEntityType(), request.getOwnerEntityId(), replaced);
            responseObserver.onNext(FinalizeAttachmentResponse.newBuilder()
                    .setReservationId(request.getReservationId())
                    .setAttachedCount(counts[0])
                    .setReleasedCount(counts[1])
                    .build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            responseObserver.onError(toStatusException(ex));
        }
    }

    @Override
    public void abortReservation(
            AbortReservationRequest request, StreamObserver<AbortReservationResponse> responseObserver) {
        try {
            UUID reservationId = request.getReservationId().isBlank() ? null : UUID.fromString(request.getReservationId());
            List<UUID> mediaIds = request.getMediaIdsList().stream().map(UUID::fromString).toList();
            int restored = lifecycleService.abortReservation(null, null, reservationId, mediaIds);
            responseObserver.onNext(AbortReservationResponse.newBuilder()
                    .setReservationId(request.getReservationId())
                    .setRestoredCount(restored)
                    .build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            responseObserver.onError(toStatusException(ex));
        }
    }

    @Override
    public void releaseMedia(ReleaseMediaRequest request, StreamObserver<ReleaseMediaResponse> responseObserver) {
        try {
            List<UUID> mediaIds = request.getMediaIdsList().stream().map(UUID::fromString).toList();
            int released = lifecycleService.releaseMedia(
                    null, null, mediaIds,
                    request.getOwnerService(), request.getOwnerEntityType(), request.getOwnerEntityId());
            responseObserver.onNext(ReleaseMediaResponse.newBuilder().setReleasedCount(released).build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            responseObserver.onError(toStatusException(ex));
        }
    }

    @Override
    public void getMediaBatch(GetMediaBatchRequest request, StreamObserver<GetMediaBatchResponse> responseObserver) {
        try {
            List<UUID> mediaIds = request.getMediaIdsList().stream().map(UUID::fromString).toList();
            List<MediaAssetEntity> items = lifecycleService.getMediaBatch(mediaIds);
            GetMediaBatchResponse.Builder builder = GetMediaBatchResponse.newBuilder();
            items.forEach(item -> builder.addItems(toSummary(item)));
            responseObserver.onNext(builder.build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            responseObserver.onError(toStatusException(ex));
        }
    }

    @Override
    public void getSignedReadUrl(
            GetSignedReadUrlRequest request, StreamObserver<GetSignedReadUrlResponse> responseObserver) {
        try {
            UUID mediaId = UUID.fromString(request.getMediaId());
            Integer ttl = request.getExpiresInSeconds() > 0 ? request.getExpiresInSeconds() : null;
            MediaReadUrlResponse res = lifecycleService.getInternalSignedReadUrl(mediaId, ttl);
            responseObserver.onNext(GetSignedReadUrlResponse.newBuilder()
                    .setMediaId(mediaId.toString())
                    .setReadUrl(res.readUrl() != null ? res.readUrl() : "")
                    .setExpiresInSeconds(res.expiresInSeconds())
                    .build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            responseObserver.onError(toStatusException(ex));
        }
    }

    @Override
    public void listStaleReservations(
            ListStaleReservationsRequest request, StreamObserver<ListStaleReservationsResponse> responseObserver) {
        try {
            List<StaleReservationGroup> groups = lifecycleService.listStaleReservations(
                    request.getOwnerService(), request.getLimit());
            ListStaleReservationsResponse.Builder builder = ListStaleReservationsResponse.newBuilder();
            for (StaleReservationGroup group : groups) {
                StaleReservationInfo.Builder info = StaleReservationInfo.newBuilder()
                        .setReservationId(group.reservationId().toString())
                        .setOwnerEntityType(nullToEmpty(group.ownerEntityType()))
                        .setOwnerEntityId(nullToEmpty(group.ownerEntityId()));
                group.mediaIds().forEach(id -> info.addMediaIds(id.toString()));
                builder.addReservations(info.build());
            }
            responseObserver.onNext(builder.build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            responseObserver.onError(toStatusException(ex));
        }
    }

    @Override
    public void resolveReservation(
            ResolveReservationRequest request, StreamObserver<ResolveReservationResponse> responseObserver) {
        try {
            UUID reservationId = UUID.fromString(request.getReservationId());
            List<UUID> replaced = request.getReplacedMediaIdsList().stream().map(UUID::fromString).toList();
            String resultingStatus = lifecycleService.resolveReservation(
                    reservationId,
                    request.getOutcome(),
                    request.getOwnerService(),
                    request.getOwnerEntityType(),
                    request.getOwnerEntityId(),
                    replaced);
            responseObserver.onNext(ResolveReservationResponse.newBuilder()
                    .setReservationId(reservationId.toString())
                    .setResultingStatus(resultingStatus)
                    .build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            responseObserver.onError(toStatusException(ex));
        }
    }

    @Override
    public void ingestDirectUpload(
            IngestDirectUploadRequest request, StreamObserver<IngestDirectUploadResponse> responseObserver) {
        try {
            UUID orgId = request.getOrganizationId().isBlank() ? null : UUID.fromString(request.getOrganizationId());
            MediaAssetEntity ingested = lifecycleService.ingestDirectUpload(
                    request.getUploaderUserId(),
                    orgId,
                    request.getPurpose(),
                    request.getFileName(),
                    request.getContentType(),
                    request.getContent().toByteArray());
            responseObserver.onNext(IngestDirectUploadResponse.newBuilder()
                    .setItem(toSummary(ingested))
                    .build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            responseObserver.onError(toStatusException(ex));
        }
    }

    private static MediaItemSummary toSummary(MediaAssetEntity item) {
        String contentType = item.getDetectedContentType() != null
                ? item.getDetectedContentType()
                : item.getDeclaredContentType();
        return MediaItemSummary.newBuilder()
                .setMediaId(item.getId().toString())
                .setPurpose(item.getPurpose().name())
                .setVisibility(item.getVisibility().name())
                .setImmutable(item.isImmutable())
                .setStatus(item.getStatus().name())
                .setBucket(nullToEmpty(item.getBucket()))
                .setObjectKey(nullToEmpty(item.getObjectKey()))
                .setPublicUrl(nullToEmpty(item.getPublicUrl()))
                .setContentType(nullToEmpty(contentType))
                .setSizeBytes(item.getSizeBytes() != null ? item.getSizeBytes() : 0L)
                .setOwnerService(nullToEmpty(item.getOwnerService()))
                .setOwnerEntityType(nullToEmpty(item.getOwnerEntityType()))
                .setOwnerEntityId(nullToEmpty(item.getOwnerEntityId()))
                .setUploaderUserId(nullToEmpty(item.getUploaderUserId()))
                .setOrganizationId(item.getOrganizationId() != null ? item.getOrganizationId().toString() : "")
                .setOriginalFileName(nullToEmpty(item.getOriginalFileName()))
                .build();
    }

    private static Throwable toStatusException(Exception ex) {
        if (ex instanceof IllegalArgumentException) {
            return Status.INVALID_ARGUMENT.withDescription(ex.getMessage()).asRuntimeException();
        }
        if (ex instanceof DomainException dex) {
            Status status = switch (dex.status().value()) {
                case 404 -> Status.NOT_FOUND;
                case 403 -> Status.PERMISSION_DENIED;
                case 400 -> Status.INVALID_ARGUMENT;
                case 409, 412, 428 -> Status.FAILED_PRECONDITION;
                default -> Status.INTERNAL;
            };
            return status.withDescription(dex.getMessage()).asRuntimeException();
        }
        return Status.INTERNAL.withDescription(ex.getMessage()).asRuntimeException();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
