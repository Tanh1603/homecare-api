package com.homecare.media.service;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.storage.MediaContentValidator;
import com.homecare.common.storage.MediaContentValidator.ValidatedMedia;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.common.storage.SupabaseStorageClient;
import com.homecare.common.storage.SupabaseStorageClient.FetchedObject;
import com.homecare.common.storage.SupabaseStorageClient.PresignedUploadResult;
import com.homecare.media.config.MediaProperties;
import com.homecare.media.dto.MediaDtos.InitUploadRequest;
import com.homecare.media.dto.MediaDtos.InitUploadResponse;
import com.homecare.media.dto.MediaDtos.MediaAssetResponse;
import com.homecare.media.dto.MediaDtos.MediaReadUrlResponse;
import com.homecare.media.dto.MediaDtos.ReconcileOrphansResponse;
import com.homecare.media.entity.MediaAssetEntity;
import com.homecare.media.entity.MediaAssetEntity.MediaStatus;
import com.homecare.media.entity.MediaProcessedEventEntity;
import com.homecare.media.repository.MediaAssetRepository;
import com.homecare.media.repository.MediaProcessedEventRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class MediaLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(MediaLifecycleService.class);
    private static final int LOCAL_FALLBACK_CACHE_LIMIT = 128;

    private static final Set<MediaStatus> CONFIRMED_STATES =
            EnumSet.of(MediaStatus.VERIFIED, MediaStatus.RESERVED, MediaStatus.ATTACHED);
    private static final Set<MediaStatus> NON_CANCELLABLE_STATES =
            EnumSet.of(MediaStatus.RESERVED, MediaStatus.ATTACHED, MediaStatus.RECONCILIATION_REQUIRED);
    private static final Set<MediaStatus> DELETE_ELIGIBLE_STATES =
            EnumSet.of(MediaStatus.CANCELLED, MediaStatus.EXPIRED);

    private final MediaAssetRepository assetRepository;
    private final MediaProcessedEventRepository processedEventRepository;
    private final SupabaseStorageClient storageClient;
    private final MediaProperties properties;
    private final TransactionTemplate txTemplate;

    private final Map<String, byte[]> localFallbackObjects = Collections.synchronizedMap(
            new LinkedHashMap<>(LOCAL_FALLBACK_CACHE_LIMIT, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                    return size() > LOCAL_FALLBACK_CACHE_LIMIT;
                }
            });

    public MediaLifecycleService(
            MediaAssetRepository assetRepository,
            MediaProcessedEventRepository processedEventRepository,
            SupabaseStorageClient storageClient,
            MediaProperties properties,
            PlatformTransactionManager transactionManager) {
        this.assetRepository = assetRepository;
        this.processedEventRepository = processedEventRepository;
        this.storageClient = storageClient;
        this.properties = properties;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    public InitUploadResponse initUpload(String uploaderUserId, InitUploadRequest request) {
        if (uploaderUserId == null || uploaderUserId.isBlank()) {
            throw new DomainException(CommonErrorCode.UNAUTHENTICATED);
        }
        MediaPurpose purpose = MediaPurpose.fromString(request.purpose());
        String normalizedContentType = SupabaseStorageClient.normalizeAndValidateContentType(
                request.contentType(), purpose.allowedMimeTypes());
        if (request.expectedSizeBytes() != null && request.expectedSizeBytes() > purpose.maxSizeBytes()) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Expected file size exceeds maximum " + purpose.maxSizeBytes() + " bytes for " + purpose.name());
        }
        int maxPending = properties.getMaxPendingUploadsPerUser();
        if (maxPending > 0) {
            long activePending = Objects.requireNonNullElse(
                    txTemplate.execute(s -> assetRepository.countByUploaderUserIdAndStatus(uploaderUserId, MediaStatus.PENDING)),
                    0L);
            if (activePending >= maxPending) {
                throw new DomainException(
                        CommonErrorCode.TOO_MANY_REQUESTS,
                        "Too many pending uploads (" + maxPending + "). Confirm or cancel existing uploads first.");
            }
        }

        UUID mediaId = UUID.randomUUID();
        String safeUser = uploaderUserId.replaceAll("[^a-zA-Z0-9_-]", "_");
        String ext = SupabaseStorageClient.resolveExtension(normalizedContentType, request.fileName());
        String initialBucket = purpose.isPublic() ? properties.getStagingBucket() : purpose.defaultBucket();
        String initialKey = purpose.name().toLowerCase(Locale.ROOT) + "/" + safeUser + "/" + mediaId + ext;

        Instant now = Instant.now();
        Instant uploadUrlExpiresAt = now.plusSeconds(SupabaseStorageClient.SIGNED_UPLOAD_URL_TTL_SECONDS);
        Instant sessionExpiresAt = now.plus(Duration.ofHours(Math.max(1, properties.getSessionTtlHours())));

        // Persist tracking metadata BEFORE contacting external Supabase Storage.
        txTemplate.executeWithoutResult(status -> assetRepository.saveAndFlush(MediaAssetEntity.builder()
                .id(mediaId)
                .uploaderUserId(uploaderUserId)
                .organizationId(request.organizationId())
                .purpose(purpose)
                .visibility(purpose.visibility())
                .immutable(purpose.immutable())
                .status(MediaStatus.PENDING)
                .bucket(initialBucket)
                .objectKey(initialKey)
                .stagingBucket(initialBucket)
                .stagingObjectKey(initialKey)
                .originalFileName(request.fileName().trim())
                .declaredContentType(normalizedContentType)
                .expectedSizeBytes(request.expectedSizeBytes())
                .uploadUrlExpiresAt(uploadUrlExpiresAt)
                .expiresAt(sessionExpiresAt)
                .createdAt(now)
                .updatedAt(now)
                .build()));

        PresignedUploadResult presigned;
        try {
            presigned = storageClient.createPresignedUpload(
                    initialBucket,
                    initialKey,
                    "/api/v1/media/local/" + initialBucket + "/" + initialKey,
                    SupabaseStorageClient.SIGNED_UPLOAD_URL_TTL_SECONDS);
        } catch (RuntimeException ex) {
            // Presigned URL was never returned; mark CANCELLED so record never lingers in PENDING.
            txTemplate.executeWithoutResult(status -> assetRepository.findById(mediaId).ifPresent(entity -> {
                entity.setStatus(MediaStatus.CANCELLED);
                entity.setDeleteAfter(Instant.now());
                entity.setLastDeleteError("presign_failed: " + truncate(ex.getMessage(), 450));
                entity.setUpdatedAt(Instant.now());
                assetRepository.saveAndFlush(entity);
            }));
            throw ex;
        }

        return new InitUploadResponse(
                mediaId,
                purpose.name(),
                purpose.visibility().name(),
                purpose.immutable(),
                presigned.bucket(),
                presigned.objectKey(),
                presigned.uploadUrl(),
                presigned.method(),
                presigned.expiresInSeconds(),
                uploadUrlExpiresAt,
                sessionExpiresAt,
                presigned.localFallback());
    }

    public void storeLocalFallbackObject(String bucket, String objectKey, byte[] bytes) {
        storeLocalFallbackObject(bucket, objectKey, bytes, null);
    }

    public void storeLocalFallbackObject(String bucket, String objectKey, byte[] bytes, String actorUserId) {
        if (storageClient.isConfigured()) {
            throw new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Local fallback upload is disabled.");
        }
        if (bucket == null || bucket.isBlank() || objectKey == null || objectKey.isBlank()
                || bucket.contains("..") || objectKey.contains("..")) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Invalid storage bucket or object key.");
        }
        if (bytes == null || bytes.length == 0) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Empty upload payload.");
        }
        if (actorUserId != null && !actorUserId.isBlank()) {
            MediaAssetEntity session = txTemplate.execute(s -> assetRepository.findByBucketAndObjectKey(bucket, objectKey)
                    .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Upload session not found.")));
            assertUploader(session, actorUserId);
            if (session.getStatus() != MediaStatus.PENDING) {
                throw new DomainException(CommonErrorCode.CONFLICT, "Upload session is not pending.");
            }
            if (bytes.length > session.getPurpose().maxSizeBytes()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Payload exceeds allowed maximum size.");
            }
        }
        localFallbackObjects.put(localCacheKey(bucket, objectKey), bytes);
    }

    public LocalFallbackObject readLocalFallbackObject(
            String bucket, String objectKey, String actorUserId, boolean isAdmin) {
        if (storageClient.isConfigured()) {
            throw new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Local fallback read is disabled.");
        }
        if (bucket == null || bucket.isBlank() || objectKey == null || objectKey.isBlank()
                || bucket.contains("..") || objectKey.contains("..")) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Invalid storage bucket or object key.");
        }
        MediaAssetEntity entity = txTemplate.execute(s -> assetRepository.findByBucketAndObjectKey(bucket, objectKey)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Media not found.")));
        assertCanReadPublicOrOwn(entity, actorUserId, isAdmin);
        if (!CONFIRMED_STATES.contains(entity.getStatus())) {
            throw new DomainException(
                    CommonErrorCode.CONFLICT,
                    "Media is not readable in status " + entity.getStatus() + ".");
        }
        byte[] bytes = localFallbackObjects.get(localCacheKey(bucket, objectKey));
        if (bytes == null) {
            throw new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Local fallback object not found.");
        }
        return new LocalFallbackObject(
                bytes,
                nonBlankOr(entity.getDetectedContentType(), entity.getDeclaredContentType()));
    }

    public MediaAssetResponse confirmUpload(UUID mediaId, String actorUserId) {
        MediaAssetEntity snapshot = txTemplate.execute(s -> assetRepository.findById(mediaId)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Media upload not found.")));
        assertUploader(snapshot, actorUserId);

        if (CONFIRMED_STATES.contains(snapshot.getStatus())) {
            return toResponse(snapshot);
        }
        if (snapshot.getStatus() != MediaStatus.PENDING) {
            throw new DomainException(
                    CommonErrorCode.CONFLICT,
                    "Upload cannot be confirmed in status " + snapshot.getStatus() + ".");
        }
        if (snapshot.getExpiresAt().isBefore(Instant.now())) {
            throw new DomainException(CommonErrorCode.CONFLICT, "Upload session has expired.");
        }

        String stagingBucket = nonBlankOr(snapshot.getStagingBucket(), snapshot.getBucket());
        String stagingKey = nonBlankOr(snapshot.getStagingObjectKey(), snapshot.getObjectKey());
        byte[] uploadedBytes = loadUploadedBytes(stagingBucket, stagingKey);
        if (uploadedBytes == null) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Uploaded file is not yet available in storage for confirmation.");
        }

        ValidatedMedia validated;
        try {
            validated = MediaContentValidator.validate(uploadedBytes, snapshot.getPurpose());
            if (snapshot.getExpectedSizeBytes() != null
                    && !snapshot.getExpectedSizeBytes().equals(validated.sizeBytes())) {
                throw new DomainException(
                        CommonErrorCode.VALIDATION_FAILED,
                        "Uploaded size " + validated.sizeBytes()
                                + " does not match expected size " + snapshot.getExpectedSizeBytes() + ".");
            }
        } catch (DomainException ex) {
            markInvalidRejected(mediaId);
            throw ex;
        }

        String finalBucket = snapshot.getBucket();
        String finalKey = snapshot.getObjectKey();
        String publicUrl = null;
        if (snapshot.getPurpose().isPublic()) {
            String ext = SupabaseStorageClient.resolveExtension(
                    validated.detectedContentType(), snapshot.getOriginalFileName());
            finalBucket = properties.getPublicBucket();
            finalKey = snapshot.getPurpose().name().toLowerCase(Locale.ROOT) + "/" + snapshot.getId() + ext;
            String trackedBucket = finalBucket;
            String trackedKey = finalKey;

            // Record target public key BEFORE promoting bytes so interrupted promotions can always clean up.
            txTemplate.executeWithoutResult(status -> {
                MediaAssetEntity tracked = assetRepository.findById(mediaId).orElseThrow();
                if (tracked.getStatus() == MediaStatus.PENDING) {
                    tracked.setBucket(trackedBucket);
                    tracked.setObjectKey(trackedKey);
                    tracked.setUpdatedAt(Instant.now());
                    assetRepository.saveAndFlush(tracked);
                }
            });

            if (storageClient.isConfigured()) {
                storageClient.uploadBytes(
                        finalBucket,
                        finalKey,
                        uploadedBytes,
                        validated.detectedContentType(),
                        true);
            } else {
                localFallbackObjects.put(localCacheKey(finalBucket, finalKey), uploadedBytes);
            }
            publicUrl = storageClient.buildPublicUrl(finalBucket, finalKey);
        }

        final String promotedUrl = publicUrl;
        final String targetBucket = finalBucket;
        final String targetKey = finalKey;
        MediaAssetEntity verified = txTemplate.execute(status -> {
            MediaAssetEntity entity = assetRepository.findById(mediaId)
                    .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND));
            if (CONFIRMED_STATES.contains(entity.getStatus())) {
                return entity;
            }
            if (entity.getStatus() != MediaStatus.PENDING) {
                throw new DomainException(CommonErrorCode.CONFLICT, "Upload changed status during confirmation.");
            }
            entity.setBucket(targetBucket);
            entity.setObjectKey(targetKey);
            entity.setPublicUrl(promotedUrl);
            entity.setDetectedContentType(validated.detectedContentType());
            entity.setSizeBytes(validated.sizeBytes());
            entity.setSha256(validated.sha256());
            entity.setStatus(MediaStatus.VERIFIED);
            entity.setUpdatedAt(Instant.now());
            return assetRepository.saveAndFlush(entity);
        });

        if (snapshot.getPurpose().isPublic() && !Objects.equals(stagingKey, targetKey)) {
            cleanupStagingAfterPromotion(mediaId, stagingBucket, stagingKey);
        }

        return toResponse(verified);
    }

    public void cancelUpload(UUID mediaId, String actorUserId, boolean isAdmin) {
        MediaAssetEntity updated = txTemplate.execute(status -> {
            MediaAssetEntity entity = assetRepository.findById(mediaId)
                    .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Media upload not found."));
            if (!isAdmin) {
                assertUploader(entity, actorUserId);
            }
            if (NON_CANCELLABLE_STATES.contains(entity.getStatus())) {
                throw new DomainException(
                        CommonErrorCode.CONFLICT,
                        "Cannot cancel media in active status " + entity.getStatus() + ".");
            }
            if (entity.getStatus() == MediaStatus.CANCELLED
                    || entity.getStatus() == MediaStatus.EXPIRED
                    || entity.getStatus() == MediaStatus.DELETE_PENDING
                    || entity.getStatus() == MediaStatus.DELETED) {
                return entity;
            }
            Instant now = Instant.now();
            boolean canDeletePublicImmediately =
                    entity.getStatus() == MediaStatus.VERIFIED && entity.getPurpose().isPublic();
            entity.setStatus(MediaStatus.CANCELLED);
            // Respect the 2-hour signed upload URL window if a client still holds a writable staging/private URL.
            entity.setDeleteAfter(canDeletePublicImmediately ? now : maxInstant(now, entity.getUploadUrlExpiresAt()));
            entity.setUpdatedAt(now);
            return assetRepository.saveAndFlush(entity);
        });
        if (updated != null && !storageClient.isConfigured()) {
            localFallbackObjects.remove(localCacheKey(updated.getBucket(), updated.getObjectKey()));
        }
    }

    public MediaAssetResponse getMetadata(UUID mediaId, String actorUserId, boolean isAdmin) {
        MediaAssetEntity entity = txTemplate.execute(s -> assetRepository.findById(mediaId)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Media not found.")));
        assertCanReadPublicOrOwn(entity, actorUserId, isAdmin);
        return toResponse(entity);
    }

    public MediaReadUrlResponse getReadUrl(UUID mediaId, String actorUserId, boolean isAdmin, Integer expiresInSeconds) {
        MediaAssetEntity entity = txTemplate.execute(s -> assetRepository.findById(mediaId)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Media not found.")));
        assertCanReadPublicOrOwn(entity, actorUserId, isAdmin);
        if (!CONFIRMED_STATES.contains(entity.getStatus())) {
            throw new DomainException(CommonErrorCode.CONFLICT, "Media is not readable in status " + entity.getStatus() + ".");
        }
        return buildReadUrlResponse(entity, expiresInSeconds);
    }

    // ---- Internal gRPC / Event Operations ----

    public List<MediaAssetEntity> reserveMedia(
            UUID reservationId,
            List<UUID> mediaIds,
            String uploaderUserId,
            UUID organizationId,
            String expectedPurpose,
            String ownerService,
            String ownerEntityType,
            String ownerEntityId) {
        if (reservationId == null || mediaIds == null || mediaIds.isEmpty()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "reservationId and mediaIds are required.");
        }
        if (ownerService == null || ownerService.isBlank()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "ownerService is required.");
        }
        MediaPurpose requiredPurpose = (expectedPurpose != null && !expectedPurpose.isBlank())
                ? MediaPurpose.fromString(expectedPurpose)
                : null;

        return txTemplate.execute(status -> {
            List<MediaAssetEntity> assets = assetRepository.findByIdIn(mediaIds);
            if (assets.size() != mediaIds.stream().distinct().count()) {
                throw new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "One or more mediaIds were not found.");
            }
            Instant now = Instant.now();
            boolean allIdempotentMatch = assets.stream().allMatch(a ->
                    reservationId.equals(a.getReservationId())
                            && (a.getStatus() == MediaStatus.RESERVED || a.getStatus() == MediaStatus.ATTACHED));
            if (allIdempotentMatch) {
                String expectedOwnerService = ownerService.trim();
                String expectedEntityType = trimToNull(ownerEntityType);
                String expectedEntityId = trimToNull(ownerEntityId);
                for (MediaAssetEntity asset : assets) {
                    assertReservationMatch(asset, uploaderUserId, organizationId, requiredPurpose, true);
                    if (!Objects.equals(expectedOwnerService, asset.getOwnerService())
                            || !Objects.equals(expectedEntityType, asset.getOwnerEntityType())
                            || !Objects.equals(expectedEntityId, asset.getOwnerEntityId())) {
                        throw new DomainException(
                                CommonErrorCode.CONFLICT,
                                "Reservation " + reservationId + " belongs to a different target entity.");
                    }
                }
                return assets;
            }

            Instant resExpires = now.plus(Duration.ofMinutes(Math.max(1, properties.getReservationSoftTtlMinutes())));
            for (MediaAssetEntity asset : assets) {
                assertReservationMatch(asset, uploaderUserId, organizationId, requiredPurpose, false);
                if (asset.getOrganizationId() == null && organizationId != null) {
                    asset.setOrganizationId(organizationId);
                }
                if (asset.getStatus() != MediaStatus.VERIFIED) {
                    throw new DomainException(CommonErrorCode.CONFLICT,
                            "Media " + asset.getId() + " is not VERIFIED (status=" + asset.getStatus() + ").");
                }
                if (asset.getExpiresAt().isBefore(now)) {
                    throw new DomainException(CommonErrorCode.CONFLICT, "Media " + asset.getId() + " session expired.");
                }
                asset.setStatus(MediaStatus.RESERVED);
                asset.setReservationId(reservationId);
                asset.setOwnerService(ownerService.trim());
                asset.setOwnerEntityType(trimToNull(ownerEntityType));
                asset.setOwnerEntityId(trimToNull(ownerEntityId));
                asset.setReservationExpiresAt(resExpires);
                asset.setUpdatedAt(now);
            }
            return assetRepository.saveAllAndFlush(assets);
        });
    }

    public int[] finalizeAttachment(
            UUID eventId,
            String eventType,
            UUID reservationId,
            List<UUID> mediaIds,
            String ownerService,
            String ownerEntityType,
            String ownerEntityId,
            List<UUID> replacedMediaIds) {
        return txTemplate.execute(status -> {
            if (eventId != null && !recordEventIfNew(eventId, eventType)) {
                return new int[]{0, 0};
            }
            List<MediaAssetEntity> targets = (mediaIds != null && !mediaIds.isEmpty())
                    ? assetRepository.findByIdIn(mediaIds)
                    : (reservationId != null ? assetRepository.findByReservationId(reservationId) : List.of());

            Instant now = Instant.now();
            int attached = 0;
            for (MediaAssetEntity entity : targets) {
                if (entity.getStatus() == MediaStatus.ATTACHED) {
                    continue;
                }
                if (entity.getStatus() == MediaStatus.RESERVED
                        || entity.getStatus() == MediaStatus.RECONCILIATION_REQUIRED
                        || entity.getStatus() == MediaStatus.VERIFIED) {
                    entity.setStatus(MediaStatus.ATTACHED);
                    if (reservationId != null) {
                        entity.setReservationId(reservationId);
                    }
                    if (ownerService != null && !ownerService.isBlank()) {
                        entity.setOwnerService(ownerService.trim());
                    }
                    if (ownerEntityType != null && !ownerEntityType.isBlank()) {
                        entity.setOwnerEntityType(ownerEntityType.trim());
                    }
                    if (ownerEntityId != null && !ownerEntityId.isBlank()) {
                        entity.setOwnerEntityId(ownerEntityId.trim());
                    }
                    entity.setReservationExpiresAt(null);
                    entity.setUpdatedAt(now);
                    attached++;
                }
            }
            if (attached > 0) {
                assetRepository.saveAllAndFlush(targets);
            }
            int released = releaseInternal(replacedMediaIds, ownerService, ownerEntityType, ownerEntityId, now);
            return new int[]{attached, released};
        });
    }

    public int abortReservation(UUID eventId, String eventType, UUID reservationId, List<UUID> mediaIds) {
        return Objects.requireNonNullElse(txTemplate.execute(status -> {
            if (eventId != null && !recordEventIfNew(eventId, eventType)) {
                return 0;
            }
            List<MediaAssetEntity> targets = (reservationId != null)
                    ? assetRepository.findByReservationId(reservationId)
                    : (mediaIds != null ? assetRepository.findByIdIn(mediaIds) : List.of());

            Instant now = Instant.now();
            int restored = 0;
            for (MediaAssetEntity entity : targets) {
                if (entity.getStatus() == MediaStatus.RESERVED
                        || entity.getStatus() == MediaStatus.RECONCILIATION_REQUIRED) {
                    if (entity.getExpiresAt().isAfter(now)) {
                        entity.setStatus(MediaStatus.VERIFIED);
                    } else {
                        entity.setStatus(MediaStatus.EXPIRED);
                        entity.setDeleteAfter(now);
                    }
                    entity.setReservationId(null);
                    entity.setOwnerService(null);
                    entity.setOwnerEntityType(null);
                    entity.setOwnerEntityId(null);
                    entity.setReservationExpiresAt(null);
                    entity.setUpdatedAt(now);
                    restored++;
                }
            }
            if (restored > 0) {
                assetRepository.saveAllAndFlush(targets);
            }
            return restored;
        }), 0);
    }

    public int releaseMedia(
            UUID eventId,
            String eventType,
            List<UUID> mediaIds,
            String ownerService,
            String ownerEntityType,
            String ownerEntityId) {
        return Objects.requireNonNullElse(txTemplate.execute(status -> {
            if (eventId != null && !recordEventIfNew(eventId, eventType)) {
                return 0;
            }
            return releaseInternal(mediaIds, ownerService, ownerEntityType, ownerEntityId, Instant.now());
        }), 0);
    }

    public List<MediaAssetEntity> getMediaBatch(List<UUID> mediaIds) {
        if (mediaIds == null || mediaIds.isEmpty()) {
            return List.of();
        }
        return txTemplate.execute(s -> assetRepository.findByIdIn(mediaIds));
    }

    public MediaReadUrlResponse getInternalSignedReadUrl(UUID mediaId, Integer expiresInSeconds) {
        MediaAssetEntity entity = txTemplate.execute(s -> assetRepository.findById(mediaId)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Media not found.")));
        if (!CONFIRMED_STATES.contains(entity.getStatus())) {
            throw new DomainException(CommonErrorCode.CONFLICT, "Media is not readable in status " + entity.getStatus() + ".");
        }
        return buildReadUrlResponse(entity, expiresInSeconds);
    }

    public List<StaleReservationGroup> listStaleReservations(String ownerService, int limit) {
        if (ownerService == null || ownerService.isBlank()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "ownerService is required.");
        }
        int capped = Math.max(1, Math.min(limit <= 0 ? 100 : limit, 500));
        return txTemplate.execute(s -> {
            List<MediaAssetEntity> rows = assetRepository.findByOwnerServiceAndStatusOrderByReservationExpiresAtAsc(
                    ownerService.trim(), MediaStatus.RECONCILIATION_REQUIRED, PageRequest.of(0, capped));
            Map<UUID, StaleReservationGroup> grouped = new LinkedHashMap<>();
            for (MediaAssetEntity row : rows) {
                if (row.getReservationId() == null) {
                    continue;
                }
                StaleReservationGroup existing = grouped.get(row.getReservationId());
                if (existing == null) {
                    grouped.put(row.getReservationId(), new StaleReservationGroup(
                            row.getReservationId(),
                            new java.util.ArrayList<>(List.of(row.getId())),
                            row.getOwnerEntityType(),
                            row.getOwnerEntityId()));
                } else {
                    existing.mediaIds().add(row.getId());
                }
            }
            return List.copyOf(grouped.values());
        });
    }

    public String resolveReservation(
            UUID reservationId,
            String outcome,
            String ownerService,
            String ownerEntityType,
            String ownerEntityId,
            List<UUID> replacedMediaIds) {
        if ("COMMITTED".equalsIgnoreCase(outcome)) {
            finalizeAttachment(null, null, reservationId, List.of(), ownerService, ownerEntityType, ownerEntityId, replacedMediaIds);
            return MediaStatus.ATTACHED.name();
        }
        if ("NOT_COMMITTED".equalsIgnoreCase(outcome)) {
            List<UUID> ids = Objects.requireNonNullElse(
                    txTemplate.execute(s -> assetRepository.findByReservationId(reservationId).stream()
                            .map(MediaAssetEntity::getId).toList()),
                    List.of());
            abortReservation(null, null, reservationId, ids);
            List<MediaAssetEntity> updated = ids.isEmpty() ? List.of() : getMediaBatch(ids);
            if (!updated.isEmpty()) {
                return updated.get(0).getStatus().name();
            }
            return MediaStatus.VERIFIED.name();
        }
        throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Unsupported resolution outcome: " + outcome);
    }

    /**
     * Synchronous bridge for legacy multipart endpoints until clients migrate to presign + confirm.
     * Enforces MediaContentValidator + x-upsert: false and persists tracking BEFORE upload.
     */
    public MediaAssetEntity ingestDirectUpload(
            String uploaderUserId,
            UUID organizationId,
            String purposeRaw,
            String fileName,
            String contentType,
            byte[] bytes) {
        if (uploaderUserId == null || uploaderUserId.isBlank()) {
            throw new DomainException(CommonErrorCode.UNAUTHENTICATED);
        }
        MediaPurpose purpose = MediaPurpose.fromString(purposeRaw);
        String declaredType = contentType == null || contentType.isBlank()
                ? "application/octet-stream"
                : contentType.trim().toLowerCase(Locale.ROOT);
        ValidatedMedia validated = MediaContentValidator.validate(bytes, purpose);

        UUID mediaId = UUID.randomUUID();
        String safeUser = uploaderUserId.replaceAll("[^a-zA-Z0-9_-]", "_");
        String ext = SupabaseStorageClient.resolveExtension(validated.detectedContentType(), fileName);
        String targetBucket = purpose.isPublic() ? properties.getPublicBucket() : purpose.defaultBucket();
        String targetKey = purpose.name().toLowerCase(Locale.ROOT) + "/" + safeUser + "/" + mediaId + ext;

        Instant now = Instant.now();
        Instant sessionExpires = now.plus(Duration.ofHours(Math.max(1, properties.getSessionTtlHours())));

        // Track metadata BEFORE writing bytes to Supabase Storage.
        txTemplate.executeWithoutResult(status -> assetRepository.saveAndFlush(MediaAssetEntity.builder()
                .id(mediaId)
                .uploaderUserId(uploaderUserId)
                .organizationId(organizationId)
                .purpose(purpose)
                .visibility(purpose.visibility())
                .immutable(purpose.immutable())
                .status(MediaStatus.PENDING)
                .bucket(targetBucket)
                .objectKey(targetKey)
                .originalFileName(fileName == null || fileName.isBlank() ? mediaId + ext : fileName.trim())
                .declaredContentType(declaredType)
                .expectedSizeBytes((long) bytes.length)
                .uploadUrlExpiresAt(now)
                .expiresAt(sessionExpires)
                .createdAt(now)
                .updatedAt(now)
                .build()));

        try {
            if (storageClient.isConfigured()) {
                storageClient.uploadBytes(
                        targetBucket,
                        targetKey,
                        bytes,
                        validated.detectedContentType(),
                        purpose.isPublic());
            } else {
                localFallbackObjects.put(localCacheKey(targetBucket, targetKey), bytes);
            }
        } catch (RuntimeException ex) {
            markInvalidRejected(mediaId);
            throw ex;
        }

        String publicUrl = purpose.isPublic() ? storageClient.buildPublicUrl(targetBucket, targetKey) : null;
        return txTemplate.execute(status -> {
            MediaAssetEntity entity = assetRepository.findById(mediaId).orElseThrow();
            entity.setPublicUrl(publicUrl);
            entity.setDetectedContentType(validated.detectedContentType());
            entity.setSizeBytes(validated.sizeBytes());
            entity.setSha256(validated.sha256());
            entity.setStatus(MediaStatus.VERIFIED);
            entity.setUpdatedAt(Instant.now());
            return assetRepository.saveAndFlush(entity);
        });
    }

    // ---- Cleanup & Reconciliation ----

    public ReconcileOrphansResponse reconcileOrphans(boolean dryRun) {
        return reconcileOrphans(dryRun, null, null, null);
    }

    public ReconcileOrphansResponse reconcileOrphans(
            boolean dryRun,
            String bucketFilter,
            String prefixFilter,
            Integer minAgeHours) {
        String cleanBucket = trimToNull(bucketFilter);
        String cleanPrefix = trimToNull(prefixFilter);
        if (cleanPrefix != null && cleanPrefix.contains("..")) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Invalid reconciliation prefix.");
        }
        Instant now = Instant.now();
        Instant ageCutoff = (minAgeHours != null && minAgeHours > 0)
                ? now.minus(Duration.ofHours(minAgeHours))
                : null;
        long expiredPendingFound = Objects.requireNonNullElse(
                txTemplate.execute(s -> assetRepository.countExpiredByStatus(MediaStatus.PENDING, now)), 0L);
        long expiredVerifiedFound = Objects.requireNonNullElse(
                txTemplate.execute(s -> assetRepository.countExpiredByStatus(MediaStatus.VERIFIED, now)), 0L);
        long staleReservationsHeld = Objects.requireNonNullElse(
                txTemplate.execute(s -> assetRepository.countByStatus(MediaStatus.RECONCILIATION_REQUIRED)), 0L);
        long deleteEligibleFound = Objects.requireNonNullElse(
                txTemplate.execute(s -> assetRepository.countEligibleForDeleteQueue(DELETE_ELIGIBLE_STATES, now)), 0L);

        if (dryRun) {
            return new ReconcileOrphansResponse(
                    true, expiredPendingFound, expiredVerifiedFound, staleReservationsHeld, deleteEligibleFound,
                    0, 0, 0, 0, 0, 0);
        }

        int pendingMarked = Objects.requireNonNullElse(
                txTemplate.execute(s -> assetRepository.markExpiredPending(now)), 0);
        int verifiedMarked = Objects.requireNonNullElse(
                txTemplate.execute(s -> assetRepository.markExpiredUnattachedVerified(now)), 0);
        int staleMarked = Objects.requireNonNullElse(
                txTemplate.execute(s -> assetRepository.markStaleReservationsForReconciliation(now)), 0);
        int deleteQueued = Objects.requireNonNullElse(
                txTemplate.execute(s -> assetRepository.enqueueEligibleForDeletion(DELETE_ELIGIBLE_STATES, now)), 0);

        List<MediaAssetEntity> batch = txTemplate.execute(s -> assetRepository.findByStatusOrderByDeleteAfterAsc(
                MediaStatus.DELETE_PENDING, PageRequest.of(0, Math.max(1, properties.getCleanupBatchSize()))));

        int succeeded = 0;
        int failed = 0;
        if (batch != null) {
            Instant deleteNow = Instant.now();
            for (MediaAssetEntity item : batch) {
                if (item.getDeleteAfter() != null && item.getDeleteAfter().isAfter(deleteNow)) {
                    continue;
                }
                if (cleanBucket != null && !cleanBucket.equals(item.getBucket())) {
                    continue;
                }
                if (cleanPrefix != null && !item.getObjectKey().startsWith(cleanPrefix)) {
                    continue;
                }
                if (ageCutoff != null && item.getCreatedAt() != null && item.getCreatedAt().isAfter(ageCutoff)) {
                    continue;
                }
                if (deleteStorageObjectsForItem(item)) {
                    succeeded++;
                } else {
                    failed++;
                }
            }
        }

        long remainingStale = Objects.requireNonNullElse(
                txTemplate.execute(s -> assetRepository.countByStatus(MediaStatus.RECONCILIATION_REQUIRED)), 0L);

        return new ReconcileOrphansResponse(
                false, expiredPendingFound, expiredVerifiedFound, remainingStale, deleteEligibleFound,
                pendingMarked, verifiedMarked, staleMarked, deleteQueued, succeeded, failed);
    }

    private boolean deleteStorageObjectsForItem(MediaAssetEntity item) {
        try {
            if (!storageClient.isConfigured()) {
                localFallbackObjects.remove(localCacheKey(item.getBucket(), item.getObjectKey()));
                if (item.getStagingObjectKey() != null) {
                    localFallbackObjects.remove(localCacheKey(
                            nonBlankOr(item.getStagingBucket(), item.getBucket()), item.getStagingObjectKey()));
                }
            } else {
                storageClient.deleteObjectOrThrow(item.getBucket(), item.getObjectKey());
                // Also remove leftover staging object if public promotion failed mid-flight.
                if (item.getStagingObjectKey() != null
                        && !Objects.equals(item.getStagingObjectKey(), item.getObjectKey())) {
                    storageClient.deleteObjectOrThrow(
                            nonBlankOr(item.getStagingBucket(), properties.getStagingBucket()),
                            item.getStagingObjectKey());
                }
            }
            txTemplate.executeWithoutResult(s -> assetRepository.findById(item.getId()).ifPresent(fresh -> {
                if (fresh.getStatus() == MediaStatus.DELETE_PENDING) {
                    fresh.setStatus(MediaStatus.DELETED);
                    fresh.setLastDeleteError(null);
                    fresh.setUpdatedAt(Instant.now());
                    assetRepository.saveAndFlush(fresh);
                }
            }));
            return true;
        } catch (Exception ex) {
            log.warn("Storage cleanup retry scheduled for media {}: {}", item.getId(), ex.getMessage());
            txTemplate.executeWithoutResult(s -> assetRepository.findById(item.getId()).ifPresent(fresh -> {
                if (fresh.getStatus() == MediaStatus.DELETE_PENDING) {
                    int nextAttempt = fresh.getDeleteAttempts() + 1;
                    long backoffSeconds = Math.min(300L * (1L << Math.min(nextAttempt - 1, 10)), 21_600L);
                    Instant now = Instant.now();
                    fresh.setDeleteAttempts(nextAttempt);
                    fresh.setDeleteAfter(now.plusSeconds(backoffSeconds));
                    fresh.setLastDeleteError(truncate(ex.getMessage(), 500));
                    fresh.setUpdatedAt(now);
                    assetRepository.saveAndFlush(fresh);
                }
            }));
            return false;
        }
    }

    private int releaseInternal(
            List<UUID> mediaIds,
            String ownerService,
            String ownerEntityType,
            String ownerEntityId,
            Instant now) {
        if (mediaIds == null || mediaIds.isEmpty()) {
            return 0;
        }
        List<MediaAssetEntity> candidates = assetRepository.findByIdIn(mediaIds);
        int released = 0;
        for (MediaAssetEntity entity : candidates) {
            if (entity.isImmutable()) {
                throw new DomainException(
                        CommonErrorCode.OPERATION_FORBIDDEN,
                        "Immutable evidence media " + entity.getId() + " cannot be released or deleted.");
            }
            if (ownerService != null && !ownerService.isBlank()
                    && entity.getOwnerService() != null
                    && !ownerService.equals(entity.getOwnerService())) {
                throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "Owner service mismatch.");
            }
            if (entity.getStatus() == MediaStatus.ATTACHED || entity.getStatus() == MediaStatus.RESERVED) {
                entity.setStatus(MediaStatus.DELETE_PENDING);
                entity.setDeleteAfter(now);
                entity.setUpdatedAt(now);
                released++;
            }
        }
        if (released > 0) {
            assetRepository.saveAllAndFlush(candidates);
        }
        return released;
    }

    private void cleanupStagingAfterPromotion(UUID mediaId, String stagingBucket, String stagingKey) {
        try {
            if (storageClient.isConfigured()) {
                storageClient.deleteObjectOrThrow(stagingBucket, stagingKey);
            } else {
                localFallbackObjects.remove(localCacheKey(stagingBucket, stagingKey));
            }
            txTemplate.executeWithoutResult(s -> assetRepository.findById(mediaId).ifPresent(entity -> {
                entity.setStagingBucket(null);
                entity.setStagingObjectKey(null);
                entity.setUpdatedAt(Instant.now());
                assetRepository.saveAndFlush(entity);
            }));
        } catch (Exception ex) {
            log.warn("Non-fatal staging delete failure for {}: {}", stagingKey, ex.getMessage());
        }
    }

    private void markInvalidRejected(UUID mediaId) {
        txTemplate.executeWithoutResult(status -> assetRepository.findById(mediaId).ifPresent(entity -> {
            if (entity.getStatus() == MediaStatus.PENDING) {
                Instant now = Instant.now();
                entity.setStatus(MediaStatus.CANCELLED);
                entity.setDeleteAfter(now);
                entity.setUpdatedAt(now);
                assetRepository.saveAndFlush(entity);
            }
        }));
    }

    private byte[] loadUploadedBytes(String bucket, String objectKey) {
        if (!storageClient.isConfigured()) {
            return localFallbackObjects.get(localCacheKey(bucket, objectKey));
        }
        FetchedObject fetched = storageClient.downloadObject(bucket, objectKey);
        return fetched != null ? fetched.bytes() : null;
    }

    private MediaReadUrlResponse buildReadUrlResponse(MediaAssetEntity entity, Integer requestedTtl) {
        int ttl = (requestedTtl != null && requestedTtl > 0)
                ? Math.min(requestedTtl, 3600)
                : properties.getSignedReadUrlTtlSeconds();
        if (entity.getVisibility() == MediaPurpose.Visibility.PUBLIC) {
            String url = entity.getPublicUrl() != null
                    ? entity.getPublicUrl()
                    : storageClient.buildPublicUrl(entity.getBucket(), entity.getObjectKey());
            return new MediaReadUrlResponse(entity.getId(), url, ttl, true);
        }
        String signed = storageClient.createSignedReadUrl(
                entity.getBucket(),
                entity.getObjectKey(),
                "/api/v1/media/local/" + entity.getBucket() + "/" + entity.getObjectKey(),
                ttl);
        return new MediaReadUrlResponse(entity.getId(), signed, ttl, false);
    }

    private boolean recordEventIfNew(UUID eventId, String eventType) {
        if (processedEventRepository.existsById(eventId)) {
            return false;
        }
        try {
            processedEventRepository.saveAndFlush(
                    new MediaProcessedEventEntity(eventId, eventType == null ? "unknown" : eventType, Instant.now()));
            return true;
        } catch (DataIntegrityViolationException duplicate) {
            return false;
        }
    }

    private static void assertReservationMatch(
            MediaAssetEntity asset,
            String uploaderUserId,
            UUID organizationId,
            MediaPurpose requiredPurpose,
            boolean strictOrgMatch) {
        if (uploaderUserId != null && !uploaderUserId.isBlank()
                && !uploaderUserId.equals(asset.getUploaderUserId())) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                    "Media " + asset.getId() + " belongs to a different uploader.");
        }
        if (organizationId != null
                && ((strictOrgMatch && !organizationId.equals(asset.getOrganizationId()))
                        || (!strictOrgMatch && asset.getOrganizationId() != null
                                && !organizationId.equals(asset.getOrganizationId())))) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                    "Media " + asset.getId() + " belongs to a different organization.");
        }
        if (requiredPurpose != null && asset.getPurpose() != requiredPurpose) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Media " + asset.getId() + " has purpose " + asset.getPurpose()
                            + " instead of " + requiredPurpose + ".");
        }
    }

    private static void assertUploader(MediaAssetEntity entity, String actorUserId) {
        if (actorUserId == null || !actorUserId.equals(entity.getUploaderUserId())) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "You do not own this media upload.");
        }
    }

    private static void assertCanReadPublicOrOwn(MediaAssetEntity entity, String actorUserId, boolean isAdmin) {
        if (entity.getVisibility() == MediaPurpose.Visibility.PUBLIC || isAdmin) {
            return;
        }
        // Once PRIVATE evidence is attached or reserved by a domain entity, uploader identity alone no longer
        // grants direct access; reads must pass domain authorization via the owning service's GetSignedReadUrl.
        if (entity.getStatus() != MediaStatus.PENDING && entity.getStatus() != MediaStatus.VERIFIED) {
            throw new DomainException(
                    CommonErrorCode.RESOURCE_FORBIDDEN,
                    "Attached private evidence must be accessed through the owning domain service.");
        }
        assertUploader(entity, actorUserId);
    }

    public static MediaAssetResponse toResponse(MediaAssetEntity entity) {
        return new MediaAssetResponse(
                entity.getId(),
                entity.getPurpose().name(),
                entity.getVisibility().name(),
                entity.isImmutable(),
                entity.getStatus().name(),
                entity.getBucket(),
                entity.getObjectKey(),
                entity.getPublicUrl(),
                entity.getOriginalFileName(),
                entity.getDetectedContentType() != null ? entity.getDetectedContentType() : entity.getDeclaredContentType(),
                entity.getSizeBytes(),
                entity.getSha256(),
                entity.getOwnerService(),
                entity.getOwnerEntityType(),
                entity.getOwnerEntityId(),
                entity.getExpiresAt(),
                entity.getCreatedAt(),
                entity.getUpdatedAt());
    }

    private static String localCacheKey(String bucket, String objectKey) {
        return bucket + "/" + objectKey;
    }

    private static String nonBlankOr(String candidate, String fallback) {
        return (candidate == null || candidate.isBlank()) ? fallback : candidate;
    }

    private static String trimToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static Instant maxInstant(Instant a, Instant b) {
        return (b != null && b.isAfter(a)) ? b : a;
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return null;
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    public record StaleReservationGroup(
            UUID reservationId,
            List<UUID> mediaIds,
            String ownerEntityType,
            String ownerEntityId) {
    }

    public record LocalFallbackObject(byte[] bytes, String contentType) {
    }
}
