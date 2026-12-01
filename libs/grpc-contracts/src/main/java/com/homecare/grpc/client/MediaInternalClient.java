package com.homecare.grpc.client;

import com.homecare.grpc.interceptor.WorkloadAuthClientInterceptor;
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
import com.homecare.media.v1.MediaInternalServiceGrpc.MediaInternalServiceBlockingStub;
import com.homecare.media.v1.ReleaseMediaRequest;
import com.homecare.media.v1.ReleaseMediaResponse;
import com.homecare.media.v1.ReserveMediaRequest;
import com.homecare.media.v1.ReserveMediaResponse;
import com.homecare.media.v1.ResolveReservationRequest;
import com.homecare.media.v1.ResolveReservationResponse;
import com.google.protobuf.ByteString;
import io.grpc.Metadata;
import io.grpc.stub.MetadataUtils;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Shared internal gRPC wrapper for domain services communicating with media-service.
 */
public class MediaInternalClient {

    private static final long DEFAULT_TIMEOUT_SECONDS = 5L;
    private static final long UPLOAD_TIMEOUT_SECONDS = 15L;

    private final MediaInternalServiceBlockingStub stub;
    private final String workloadToken;

    public MediaInternalClient(MediaInternalServiceBlockingStub stub, String workloadToken) {
        this.stub = stub;
        this.workloadToken = workloadToken;
    }

    public ReserveMediaResponse reserveMedia(
            UUID reservationId,
            List<UUID> mediaIds,
            String uploaderUserId,
            UUID organizationId,
            String expectedPurpose,
            String ownerService,
            String ownerEntityType,
            String ownerEntityId) {
        ReserveMediaRequest.Builder builder = ReserveMediaRequest.newBuilder()
                .setReservationId(reservationId.toString())
                .setUploaderUserId(nullToEmpty(uploaderUserId))
                .setOrganizationId(organizationId != null ? organizationId.toString() : "")
                .setExpectedPurpose(nullToEmpty(expectedPurpose))
                .setOwnerService(nullToEmpty(ownerService))
                .setOwnerEntityType(nullToEmpty(ownerEntityType))
                .setOwnerEntityId(nullToEmpty(ownerEntityId));
        mediaIds.forEach(id -> builder.addMediaIds(id.toString()));
        return withAuth(DEFAULT_TIMEOUT_SECONDS).reserveMedia(builder.build());
    }

    public FinalizeAttachmentResponse finalizeAttachment(
            UUID reservationId,
            List<UUID> mediaIds,
            String ownerService,
            String ownerEntityType,
            String ownerEntityId,
            List<UUID> replacedMediaIds) {
        FinalizeAttachmentRequest.Builder builder = FinalizeAttachmentRequest.newBuilder()
                .setReservationId(reservationId != null ? reservationId.toString() : "")
                .setOwnerService(nullToEmpty(ownerService))
                .setOwnerEntityType(nullToEmpty(ownerEntityType))
                .setOwnerEntityId(nullToEmpty(ownerEntityId));
        if (mediaIds != null) {
            mediaIds.forEach(id -> builder.addMediaIds(id.toString()));
        }
        if (replacedMediaIds != null) {
            replacedMediaIds.forEach(id -> builder.addReplacedMediaIds(id.toString()));
        }
        return withAuth(DEFAULT_TIMEOUT_SECONDS).finalizeAttachment(builder.build());
    }

    public AbortReservationResponse abortReservation(UUID reservationId, List<UUID> mediaIds, String reason) {
        AbortReservationRequest.Builder builder = AbortReservationRequest.newBuilder()
                .setReservationId(reservationId != null ? reservationId.toString() : "")
                .setReason(nullToEmpty(reason));
        if (mediaIds != null) {
            mediaIds.forEach(id -> builder.addMediaIds(id.toString()));
        }
        return withAuth(DEFAULT_TIMEOUT_SECONDS).abortReservation(builder.build());
    }

    public ReleaseMediaResponse releaseMedia(
            List<UUID> mediaIds,
            String ownerService,
            String ownerEntityType,
            String ownerEntityId,
            String reason) {
        ReleaseMediaRequest.Builder builder = ReleaseMediaRequest.newBuilder()
                .setOwnerService(nullToEmpty(ownerService))
                .setOwnerEntityType(nullToEmpty(ownerEntityType))
                .setOwnerEntityId(nullToEmpty(ownerEntityId))
                .setReason(nullToEmpty(reason));
        mediaIds.forEach(id -> builder.addMediaIds(id.toString()));
        return withAuth(DEFAULT_TIMEOUT_SECONDS).releaseMedia(builder.build());
    }

    public GetMediaBatchResponse getMediaBatch(List<UUID> mediaIds) {
        GetMediaBatchRequest.Builder builder = GetMediaBatchRequest.newBuilder();
        mediaIds.forEach(id -> builder.addMediaIds(id.toString()));
        return withAuth(DEFAULT_TIMEOUT_SECONDS).getMediaBatch(builder.build());
    }

    public String getSignedReadUrl(UUID mediaId, int expiresInSeconds) {
        GetSignedReadUrlResponse response = withAuth(DEFAULT_TIMEOUT_SECONDS).getSignedReadUrl(
                GetSignedReadUrlRequest.newBuilder()
                        .setMediaId(mediaId.toString())
                        .setExpiresInSeconds(expiresInSeconds)
                        .build());
        return response.getReadUrl();
    }

    public ListStaleReservationsResponse listStaleReservations(String ownerService, int limit) {
        return withAuth(DEFAULT_TIMEOUT_SECONDS).listStaleReservations(
                ListStaleReservationsRequest.newBuilder()
                        .setOwnerService(nullToEmpty(ownerService))
                        .setLimit(limit)
                        .build());
    }

    public ResolveReservationResponse resolveReservation(
            UUID reservationId,
            String outcome,
            String ownerService,
            String ownerEntityType,
            String ownerEntityId,
            List<UUID> replacedMediaIds) {
        ResolveReservationRequest.Builder builder = ResolveReservationRequest.newBuilder()
                .setReservationId(reservationId.toString())
                .setOutcome(outcome)
                .setOwnerService(nullToEmpty(ownerService))
                .setOwnerEntityType(nullToEmpty(ownerEntityType))
                .setOwnerEntityId(nullToEmpty(ownerEntityId));
        if (replacedMediaIds != null) {
            replacedMediaIds.forEach(id -> builder.addReplacedMediaIds(id.toString()));
        }
        return withAuth(DEFAULT_TIMEOUT_SECONDS).resolveReservation(builder.build());
    }

    public IngestDirectUploadResponse ingestDirectUpload(
            String uploaderUserId,
            UUID organizationId,
            String purpose,
            String fileName,
            String contentType,
            byte[] content) {
        return withAuth(UPLOAD_TIMEOUT_SECONDS).ingestDirectUpload(
                IngestDirectUploadRequest.newBuilder()
                        .setUploaderUserId(nullToEmpty(uploaderUserId))
                        .setOrganizationId(organizationId != null ? organizationId.toString() : "")
                        .setPurpose(nullToEmpty(purpose))
                        .setFileName(nullToEmpty(fileName))
                        .setContentType(nullToEmpty(contentType))
                        .setContent(ByteString.copyFrom(content))
                        .build());
    }

    private MediaInternalServiceBlockingStub withAuth(long timeoutSeconds) {
        Metadata metadata = new Metadata();
        if (workloadToken != null && !workloadToken.isBlank()) {
            metadata.put(WorkloadAuthClientInterceptor.WORKLOAD_TOKEN_KEY, workloadToken);
        }
        return stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
                .withDeadlineAfter(timeoutSeconds, TimeUnit.SECONDS);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
