package com.homecare.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homecare.common.error.DomainException;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.common.storage.SupabaseStorageClient;
import com.homecare.common.storage.SupabaseStorageClient.FetchedObject;
import com.homecare.common.storage.SupabaseStorageClient.PresignedUploadResult;
import com.homecare.media.config.MediaProperties;
import com.homecare.media.dto.MediaDtos.InitUploadRequest;
import com.homecare.media.dto.MediaDtos.InitUploadResponse;
import com.homecare.media.dto.MediaDtos.MediaAssetResponse;
import com.homecare.media.entity.MediaAssetEntity;
import com.homecare.media.entity.MediaAssetEntity.MediaStatus;
import com.homecare.media.repository.MediaAssetRepository;
import com.homecare.media.repository.MediaProcessedEventRepository;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootTest
@ActiveProfiles("test")
class MediaLifecycleServiceTest {

    @Autowired
    private MediaAssetRepository assetRepository;

    @Autowired
    private MediaProcessedEventRepository processedEventRepository;

    @Autowired
    private MediaProperties properties;

    @Autowired
    private PlatformTransactionManager txManager;

    private SupabaseStorageClient remoteStorage;
    private MediaLifecycleService service;

    @BeforeEach
    void setup() {
        assetRepository.deleteAll();
        processedEventRepository.deleteAll();
        remoteStorage = mock(SupabaseStorageClient.class);
        when(remoteStorage.isConfigured()).thenReturn(true);
        service = new MediaLifecycleService(
                assetRepository, processedEventRepository, remoteStorage, properties, txManager);
    }

    @Test
    void initPersistsMetadataBeforePresignAndMarksCancelledIfPresignFails() {
        when(remoteStorage.createPresignedUpload(anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    // DB row MUST already be committed as PENDING before storage call returns
                    assertThat(assetRepository.findAll())
                            .hasSize(1)
                            .allSatisfy(a -> assertThat(a.getStatus()).isEqualTo(MediaStatus.PENDING));
                    return new PresignedUploadResult(
                            "https://supa/sign/1", inv.getArgument(0), inv.getArgument(1), "tok", 7200, "PUT", false);
                });

        InitUploadResponse res = service.initUpload("user-1", new InitUploadRequest(
                "PRIVATE_DOCUMENT", "license.pdf", "application/pdf", 100L, null));
        assertThat(res.bucket()).isEqualTo("organization-evidence");
        assertThat(assetRepository.findById(res.mediaId()).orElseThrow().getStatus()).isEqualTo(MediaStatus.PENDING);

        // Now simulate Supabase failure on presign
        when(remoteStorage.createPresignedUpload(anyString(), anyString(), anyString(), anyInt()))
                .thenThrow(new IllegalStateException("Supabase timeout"));

        assertThatThrownBy(() -> service.initUpload("user-1", new InitUploadRequest(
                "PRIVATE_DOCUMENT", "bad.pdf", "application/pdf", 100L, null)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(assetRepository.findAll().stream().filter(a -> a.getStatus() == MediaStatus.CANCELLED)).hasSize(1);
    }

    @Test
    void confirmsValidPublicCatalogImagePromotesWithNoOverwriteAndAllowsDuplicateConfirm() throws Exception {
        byte[] png = createTinyImage("png");
        stubPresignedUrl();
        when(remoteStorage.downloadObject(eq("media-staging"), anyString()))
                .thenReturn(new FetchedObject(png, "image/png", png.length));
        when(remoteStorage.buildPublicUrl(eq("public-catalog"), anyString()))
                .thenAnswer(inv -> "https://cdn.supa/" + inv.getArgument(1));

        InitUploadResponse init = service.initUpload("seller-1", new InitUploadRequest(
                "PUBLIC_IMAGE", "washer.png", "image/png", (long) png.length, null));
        assertThat(init.bucket()).isEqualTo("media-staging");
        assertThat(init.visibility()).isEqualTo("PUBLIC");
        assertThat(init.immutable()).isFalse();

        MediaAssetResponse confirmed = service.confirmUpload(init.mediaId(), "seller-1");
        assertThat(confirmed.status()).isEqualTo("VERIFIED");
        assertThat(confirmed.bucket()).isEqualTo("public-catalog");
        assertThat(confirmed.publicUrl()).startsWith("https://cdn.supa/public_image/");
        assertThat(confirmed.sha256()).hasSize(64);
        verify(remoteStorage).uploadBytes(eq("public-catalog"), anyString(), eq(png), eq("image/png"), eq(true));
        verify(remoteStorage).deleteObjectOrThrow(eq("media-staging"), eq(init.objectKey()));

        // Duplicate confirm returns idempotently without re-downloading or re-uploading
        MediaAssetResponse duplicate = service.confirmUpload(init.mediaId(), "seller-1");
        assertThat(duplicate.mediaId()).isEqualTo(confirmed.mediaId());
        assertThat(duplicate.status()).isEqualTo("VERIFIED");
    }

    @Test
    void rejectsSpoofedContentOversizedAndUnauthorizedUsers() {
        stubPresignedUrl();
        InitUploadResponse init = service.initUpload("owner-1", new InitUploadRequest(
                "PRIVATE_IMAGE", "photo.jpg", "image/jpeg", 50L, null));

        // Stranger cannot confirm or read private media
        assertThatThrownBy(() -> service.confirmUpload(init.mediaId(), "stranger-2"))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> service.getMetadata(init.mediaId(), "stranger-2", false))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> service.cancelUpload(init.mediaId(), "stranger-2", false))
                .isInstanceOf(DomainException.class);

        // Oversized expectation rejected at init
        assertThatThrownBy(() -> service.initUpload("owner-1", new InitUploadRequest(
                "PRIVATE_IMAGE", "huge.jpg", "image/jpeg", 10_000_000L, null)))
                .isInstanceOf(DomainException.class);

        // Spoofed bytes rejected on confirm and record marked CANCELLED for deletion
        byte[] exeBytes = "MZ_NOT_AN_IMAGE_PAYLOAD_123456789012345678901234567890".getBytes(StandardCharsets.US_ASCII);
        when(remoteStorage.downloadObject(eq("booking-work-evidence"), eq(init.objectKey())))
                .thenReturn(new FetchedObject(exeBytes, "image/jpeg", exeBytes.length));

        assertThatThrownBy(() -> service.confirmUpload(init.mediaId(), "owner-1"))
                .isInstanceOf(DomainException.class);
        assertThat(assetRepository.findById(init.mediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaStatus.CANCELLED);
    }

    @Test
    void respectsSignedUploadWindowBeforeDeletingCancelledPendingAndCleansExpiredVerified() throws Exception {
        byte[] jpeg = createTinyImage("jpeg");
        stubPresignedUrl();
        InitUploadResponse pendingCancel = service.initUpload("u1", new InitUploadRequest(
                "PRIVATE_IMAGE", "cancel.jpg", "image/jpeg", null, null));

        service.cancelUpload(pendingCancel.mediaId(), "u1", false);
        MediaAssetEntity cancelled = assetRepository.findById(pendingCancel.mediaId()).orElseThrow();
        assertThat(cancelled.getStatus()).isEqualTo(MediaStatus.CANCELLED);
        assertThat(cancelled.getDeleteAfter()).isAfter(Instant.now().plusSeconds(3600));

        // Cleanup now must NOT delete because the 2-hour signed upload URL is still active
        var batchNow = service.reconcileOrphans(false);
        assertThat(batchNow.deletedSucceeded()).isEqualTo(0);
        verify(remoteStorage, never()).deleteObjectOrThrow(anyString(), eq(pendingCancel.objectKey()));

        // Once 2h window passes, cleanup deletes it safely
        cancelled.setDeleteAfter(Instant.now().minusSeconds(10));
        assetRepository.saveAndFlush(cancelled);
        var batchLater = service.reconcileOrphans(false);
        assertThat(batchLater.deletedSucceeded()).isEqualTo(1);
        assertThat(assetRepository.findById(pendingCancel.mediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaStatus.DELETED);

        // Unattached VERIFIED past 24h TTL expires and is cleaned up
        InitUploadResponse abandoned = service.initUpload("u1", new InitUploadRequest(
                "PRIVATE_IMAGE", "abandoned.jpg", "image/jpeg", (long) jpeg.length, null));
        when(remoteStorage.downloadObject(eq("booking-work-evidence"), eq(abandoned.objectKey())))
                .thenReturn(new FetchedObject(jpeg, "image/jpeg", jpeg.length));
        service.confirmUpload(abandoned.mediaId(), "u1");
        MediaAssetEntity expiredVerified = assetRepository.findById(abandoned.mediaId()).orElseThrow();
        expiredVerified.setExpiresAt(Instant.now().minusSeconds(60));
        assetRepository.saveAndFlush(expiredVerified);

        var batchExpired = service.reconcileOrphans(false);
        assertThat(batchExpired.expiredVerifiedTransitioned()).isEqualTo(1);
        assertThat(batchExpired.deletedSucceeded()).isEqualTo(1);
        assertThat(assetRepository.findById(abandoned.mediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaStatus.DELETED);
    }

    @Test
    void neverDeletesReservedOrAttachedOrReconciliationRequiredMediaOnAgeAndSupportsLateCommit() throws Exception {
        byte[] jpeg = createTinyImage("jpeg");
        stubPresignedUrl();
        InitUploadResponse upload = service.initUpload("tech-1", new InitUploadRequest(
                "PRIVATE_IMAGE", "work.jpg", "image/jpeg", (long) jpeg.length, null));
        when(remoteStorage.downloadObject(eq("booking-work-evidence"), eq(upload.objectKey())))
                .thenReturn(new FetchedObject(jpeg, "image/jpeg", jpeg.length));
        service.confirmUpload(upload.mediaId(), "tech-1");

        UUID reservationId = UUID.randomUUID();
        service.reserveMedia(reservationId, List.of(upload.mediaId()), "tech-1", null,
                "PRIVATE_IMAGE", "booking-service", "BOOKING", "b-1");

        // Tightened private read: once RESERVED/ATTACHED, uploader cannot bypass domain auth via direct read; admin can
        assertThatThrownBy(() -> service.getMetadata(upload.mediaId(), "tech-1", false))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("owning domain service");
        assertThat(service.getMetadata(upload.mediaId(), "admin-1", true).mediaId()).isEqualTo(upload.mediaId());

        // Age both expiresAt and reservationExpiresAt past now
        MediaAssetEntity entity = assetRepository.findById(upload.mediaId()).orElseThrow();
        entity.setExpiresAt(Instant.now().minusSeconds(7200));
        entity.setReservationExpiresAt(Instant.now().minusSeconds(60));
        assetRepository.saveAndFlush(entity);

        var cleanup = service.reconcileOrphans(false);
        assertThat(cleanup.staleReservationsMarked()).isEqualTo(1);
        assertThat(cleanup.deletedSucceeded()).isEqualTo(0);
        verify(remoteStorage, never()).deleteObjectOrThrow(anyString(), eq(upload.objectKey()));

        MediaAssetEntity held = assetRepository.findById(upload.mediaId()).orElseThrow();
        assertThat(held.getStatus()).isEqualTo(MediaStatus.RECONCILIATION_REQUIRED);

        // Late outbox arrival still commits to ATTACHED!
        int[] counts = service.finalizeAttachment(UUID.randomUUID(), "media.attached.v1", reservationId,
                List.of(upload.mediaId()), "booking-service", "BOOKING", "b-1", List.of());
        assertThat(counts[0]).isEqualTo(1);
        assertThat(assetRepository.findById(upload.mediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaStatus.ATTACHED);

        // Immutable attached evidence cannot be released/deleted
        assertThatThrownBy(() -> service.releaseMedia(
                null, null, List.of(upload.mediaId()), "booking-service", "BOOKING", "b-1"))
                .isInstanceOf(DomainException.class);
    }

    @Test
    void handlesConcurrentReserveAndCleanupRaceSafely() throws Exception {
        byte[] jpeg = createTinyImage("jpeg");
        stubPresignedUrl();
        InitUploadResponse upload = service.initUpload("u1", new InitUploadRequest(
                "PRIVATE_IMAGE", "race.jpg", "image/jpeg", (long) jpeg.length, null));
        when(remoteStorage.downloadObject(eq("booking-work-evidence"), eq(upload.objectKey())))
                .thenReturn(new FetchedObject(jpeg, "image/jpeg", jpeg.length));
        service.confirmUpload(upload.mediaId(), "u1");

        MediaAssetEntity verified = assetRepository.findById(upload.mediaId()).orElseThrow();
        verified.setExpiresAt(Instant.now().minusSeconds(5));
        assetRepository.saveAndFlush(verified);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            Future<Boolean> reserveFuture = pool.submit(() -> {
                ready.countDown();
                go.await();
                try {
                    service.reserveMedia(UUID.randomUUID(), List.of(upload.mediaId()), "u1", null,
                            "PRIVATE_IMAGE", "booking-service", "BOOKING", "b-race");
                    return true;
                } catch (Exception ex) {
                    return false;
                }
            });
            Future<Long> cleanupFuture = pool.submit(() -> {
                ready.countDown();
                go.await();
                return service.reconcileOrphans(false).expiredVerifiedTransitioned();
            });
            ready.await();
            go.countDown();

            boolean reserved = reserveFuture.get();
            cleanupFuture.get();
            MediaAssetEntity after = assetRepository.findById(upload.mediaId()).orElseThrow();
            assertThat(reserved).isFalse();
            assertThat(after.getStatus()).isIn(MediaStatus.EXPIRED, MediaStatus.DELETE_PENDING, MediaStatus.DELETED);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void retriesFailedDeletionWithBackoffAndCleansInterruptedPublicPromotion() throws Exception {
        byte[] png = createTinyImage("png");
        stubPresignedUrl();
        InitUploadResponse upload = service.initUpload("seller-1", new InitUploadRequest(
                "PUBLIC_IMAGE", "interrupted.png", "image/png", (long) png.length, null));
        when(remoteStorage.downloadObject(eq("media-staging"), eq(upload.objectKey())))
                .thenReturn(new FetchedObject(png, "image/png", png.length));
        doThrow(new IllegalStateException("Network interruption after promotion"))
                .when(remoteStorage)
                .uploadBytes(eq("public-catalog"), anyString(), eq(png), eq("image/png"), eq(true));

        assertThatThrownBy(() -> service.confirmUpload(upload.mediaId(), "seller-1"))
                .isInstanceOf(IllegalStateException.class);

        MediaAssetEntity interrupted = assetRepository.findById(upload.mediaId()).orElseThrow();
        // Both staging and target public key are tracked!
        assertThat(interrupted.getStagingObjectKey()).isEqualTo(upload.objectKey());
        assertThat(interrupted.getBucket()).isEqualTo("public-catalog");
        assertThat(interrupted.getObjectKey()).startsWith("public_image/");

        interrupted.setExpiresAt(Instant.now().minusSeconds(60));
        interrupted.setUploadUrlExpiresAt(Instant.now().minusSeconds(60));
        assetRepository.saveAndFlush(interrupted);

        // First delete attempt fails -> backoff scheduled
        doThrow(new IllegalStateException("Supabase 503"))
                .when(remoteStorage)
                .deleteObjectOrThrow(eq("public-catalog"), eq(interrupted.getObjectKey()));

        var firstTry = service.reconcileOrphans(false);
        assertThat(firstTry.deleteFailedRetryScheduled()).isEqualTo(1);
        MediaAssetEntity retrying = assetRepository.findById(upload.mediaId()).orElseThrow();
        assertThat(retrying.getStatus()).isEqualTo(MediaStatus.DELETE_PENDING);
        assertThat(retrying.getDeleteAttempts()).isEqualTo(1);
        assertThat(retrying.getDeleteAfter()).isAfter(Instant.now().plusSeconds(120));

        // Second retry succeeds and cleans BOTH public-catalog and staging keys
        retrying.setDeleteAfter(Instant.now().minusSeconds(5));
        assetRepository.saveAndFlush(retrying);
        org.mockito.Mockito.doNothing().when(remoteStorage).deleteObjectOrThrow(anyString(), anyString());

        var secondTry = service.reconcileOrphans(false);
        assertThat(secondTry.deletedSucceeded()).isEqualTo(1);
        verify(remoteStorage, org.mockito.Mockito.times(2))
                .deleteObjectOrThrow(eq("public-catalog"), eq(interrupted.getObjectKey()));
        verify(remoteStorage).deleteObjectOrThrow(eq("media-staging"), eq(upload.objectKey()));
        assertThat(assetRepository.findById(upload.mediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaStatus.DELETED);
    }

    @Test
    void atomicReplacementSchedulesOldMutableCatalogImageForDeletionOnCommit() throws Exception {
        byte[] png = createTinyImage("png");
        stubPresignedUrl();
        when(remoteStorage.downloadObject(eq("media-staging"), anyString()))
                .thenReturn(new FetchedObject(png, "image/png", png.length));
        when(remoteStorage.buildPublicUrl(eq("public-catalog"), anyString()))
                .thenAnswer(inv -> "https://cdn.supa/" + inv.getArgument(1));

        InitUploadResponse oldInit = service.initUpload("seller-1", new InitUploadRequest(
                "PUBLIC_IMAGE", "old.png", "image/png", (long) png.length, null));
        service.confirmUpload(oldInit.mediaId(), "seller-1");
        UUID oldRes = UUID.randomUUID();
        service.reserveMedia(oldRes, List.of(oldInit.mediaId()), "seller-1", null,
                "PUBLIC_IMAGE", "commerce-service", "PRODUCT", "prod-1");
        service.finalizeAttachment(UUID.randomUUID(), "media.attached.v1", oldRes,
                List.of(oldInit.mediaId()), "commerce-service", "PRODUCT", "prod-1", List.of());

        InitUploadResponse newInit = service.initUpload("seller-1", new InitUploadRequest(
                "PUBLIC_IMAGE", "new.png", "image/png", (long) png.length, null));
        service.confirmUpload(newInit.mediaId(), "seller-1");
        UUID newRes = UUID.randomUUID();
        service.reserveMedia(newRes, List.of(newInit.mediaId()), "seller-1", null,
                "PUBLIC_IMAGE", "commerce-service", "PRODUCT", "prod-1");
        int[] counts = service.finalizeAttachment(UUID.randomUUID(), "media.attached.v1", newRes,
                List.of(newInit.mediaId()), "commerce-service", "PRODUCT", "prod-1", List.of(oldInit.mediaId()));

        assertThat(counts[0]).isEqualTo(1);
        assertThat(counts[1]).isEqualTo(1);
        assertThat(assetRepository.findById(newInit.mediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaStatus.ATTACHED);
        assertThat(assetRepository.findById(oldInit.mediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaStatus.DELETE_PENDING);
    }

    @Test
    void legacyPurposeAliasesNormalizeToCanonicalPoliciesAcrossUploadAndReserve() throws Exception {
        byte[] jpeg = createTinyImage("jpeg");
        stubPresignedUrl();
        InitUploadResponse init = service.initUpload("user-legacy", new InitUploadRequest(
                "ORG_LEGAL_EVIDENCE", "legacy.jpg", "image/jpeg", (long) jpeg.length, null));
        assertThat(init.purpose()).isEqualTo("PRIVATE_DOCUMENT");

        when(remoteStorage.downloadObject(eq("organization-evidence"), eq(init.objectKey())))
                .thenReturn(new FetchedObject(jpeg, "image/jpeg", jpeg.length));
        MediaAssetResponse confirmed = service.confirmUpload(init.mediaId(), "user-legacy");
        assertThat(confirmed.purpose()).isEqualTo("PRIVATE_DOCUMENT");

        List<MediaAssetEntity> reserved = service.reserveMedia(
                UUID.randomUUID(), List.of(init.mediaId()), "user-legacy", null,
                "PRIVATE_DOCUMENT", "provider-service", "ORGANIZATION", "org-legacy");
        assertThat(reserved).hasSize(1);
        assertThat(reserved.get(0).getPurpose()).isEqualTo(MediaPurpose.PRIVATE_DOCUMENT);
    }

    @Test
    void enforcesCrossOrganizationCrossPurposeAndPreventsAttachedReassignment() throws Exception {
        byte[] jpeg = createTinyImage("jpeg");
        stubPresignedUrl();
        UUID orgA = UUID.randomUUID();
        UUID orgB = UUID.randomUUID();

        InitUploadResponse init = service.initUpload("user-auth", new InitUploadRequest(
                "PRIVATE_EVIDENCE", "proof.jpg", "image/jpeg", (long) jpeg.length, orgA));
        when(remoteStorage.downloadObject(eq("booking-work-evidence"), eq(init.objectKey())))
                .thenReturn(new FetchedObject(jpeg, "image/jpeg", jpeg.length));
        service.confirmUpload(init.mediaId(), "user-auth");

        // Cross-organization reservation rejected
        assertThatThrownBy(() -> service.reserveMedia(
                UUID.randomUUID(), List.of(init.mediaId()), "user-auth", orgB,
                "PRIVATE_EVIDENCE", "booking-service", "DISPUTE", "d-1"))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("different organization");

        // Cross-purpose reservation rejected
        assertThatThrownBy(() -> service.reserveMedia(
                UUID.randomUUID(), List.of(init.mediaId()), "user-auth", orgA,
                "PUBLIC_IMAGE", "commerce-service", "PRODUCT", "p-1"))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("instead of PUBLIC_IMAGE");

        // Valid reservation + attach, then reassignment attempt rejected
        UUID resId = UUID.randomUUID();
        service.reserveMedia(resId, List.of(init.mediaId()), "user-auth", orgA,
                "PRIVATE_EVIDENCE", "booking-service", "DISPUTE", "d-1");
        service.finalizeAttachment(UUID.randomUUID(), "media.attached.v1", resId,
                List.of(init.mediaId()), "booking-service", "DISPUTE", "d-1", List.of());

        assertThatThrownBy(() -> service.reserveMedia(
                UUID.randomUUID(), List.of(init.mediaId()), "user-auth", orgA,
                "PRIVATE_EVIDENCE", "booking-service", "DISPUTE", "d-2"))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("not VERIFIED");

        // Idempotent retry with same reservationId succeeds when all attributes match
        List<MediaAssetEntity> idempotentOk = service.reserveMedia(
                resId, List.of(init.mediaId()), "user-auth", orgA,
                "PRIVATE_EVIDENCE", "booking-service", "DISPUTE", "d-1");
        assertThat(idempotentOk).hasSize(1);

        // Idempotent retry with mismatched uploader, org, policy, or target entity is rejected
        assertThatThrownBy(() -> service.reserveMedia(
                resId, List.of(init.mediaId()), "other-user", orgA,
                "PRIVATE_EVIDENCE", "booking-service", "DISPUTE", "d-1"))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("different uploader");
        assertThatThrownBy(() -> service.reserveMedia(
                resId, List.of(init.mediaId()), "user-auth", orgB,
                "PRIVATE_EVIDENCE", "booking-service", "DISPUTE", "d-1"))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("different organization");
        assertThatThrownBy(() -> service.reserveMedia(
                resId, List.of(init.mediaId()), "user-auth", orgA,
                "PUBLIC_IMAGE", "booking-service", "DISPUTE", "d-1"))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("instead of PUBLIC_IMAGE");
        assertThatThrownBy(() -> service.reserveMedia(
                resId, List.of(init.mediaId()), "user-auth", orgA,
                "PRIVATE_EVIDENCE", "booking-service", "DISPUTE", "d-other"))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("different target entity");
    }

    private void stubPresignedUrl() {
        when(remoteStorage.createPresignedUpload(anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> new PresignedUploadResult(
                        "https://supa/upload/" + inv.getArgument(1),
                        inv.getArgument(0),
                        inv.getArgument(1),
                        "tok",
                        7200,
                        "PUT",
                        false));
    }

    private static byte[] createTinyImage(String format) throws Exception {
        BufferedImage img = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, format, out);
        return out.toByteArray();
    }
}
