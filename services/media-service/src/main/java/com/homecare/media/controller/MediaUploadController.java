package com.homecare.media.controller;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.homecare.common.security.RbacConstants;
import com.homecare.common.security.SupabaseJwtConverterSupport;
import com.homecare.common.web.ApiMessages;
import com.homecare.common.web.ApiResponse;
import com.homecare.common.web.servlet.ServletApiResponseFactory;
import com.homecare.media.dto.MediaDtos.InitUploadRequest;
import com.homecare.media.dto.MediaDtos.InitUploadResponse;
import com.homecare.media.dto.MediaDtos.MediaAssetResponse;
import com.homecare.media.dto.MediaDtos.MediaReadUrlResponse;
import com.homecare.media.dto.MediaDtos.ReconcileOrphansResponse;
import com.homecare.media.service.MediaLifecycleService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RequestMapping("/api/v1")
@RestController
@RequiredArgsConstructor
@Tag(name = "Media", description = "Centralized upload lifecycle, validation, and read URLs")
public class MediaUploadController {

    private final MediaLifecycleService lifecycleService;
    private final ServletApiResponseFactory responseFactory;

    @Operation(summary = "Initialize presigned upload session and persist metadata before upload URL issuance")
    @PostMapping("/media/uploads/init")
    public ResponseEntity<ApiResponse<InitUploadResponse>> initUpload(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody InitUploadRequest request,
            HttpServletRequest httpRequest) {
        InitUploadResponse response = lifecycleService.initUpload(jwt.getSubject(), request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(responseFactory.created(ApiMessages.CREATED, response, httpRequest));
    }

    @Operation(summary = "Confirm uploaded file and validate magic bytes, image dimensions, and size")
    @PostMapping("/media/uploads/{mediaId}/confirm")
    public ResponseEntity<ApiResponse<MediaAssetResponse>> confirmUpload(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID mediaId,
            HttpServletRequest httpRequest) {
        MediaAssetResponse response = lifecycleService.confirmUpload(mediaId, jwt.getSubject());
        return ResponseEntity.ok(responseFactory.ok(ApiMessages.UPDATED, response, httpRequest));
    }

    @Operation(summary = "Cancel an unattached media upload")
    @DeleteMapping("/media/uploads/{mediaId}")
    public ResponseEntity<Void> cancelUpload(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID mediaId) {
        lifecycleService.cancelUpload(mediaId, jwt.getSubject(), isAdmin(jwt));
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Resolve authorized media metadata (uploader/admin for PRIVATE, any authenticated user for PUBLIC)")
    @GetMapping("/media/{mediaId}")
    public ResponseEntity<ApiResponse<MediaAssetResponse>> getMetadata(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID mediaId,
            HttpServletRequest httpRequest) {
        MediaAssetResponse response = lifecycleService.getMetadata(mediaId, jwt.getSubject(), isAdmin(jwt));
        return ResponseEntity.ok(responseFactory.ok(ApiMessages.RETRIEVED, response, httpRequest));
    }

    @Operation(summary = "Generate short-lived signed read URL or public catalog URL")
    @GetMapping("/media/{mediaId}/read-url")
    public ResponseEntity<ApiResponse<MediaReadUrlResponse>> getReadUrl(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID mediaId,
            @RequestParam(required = false) Integer expiresInSeconds,
            HttpServletRequest httpRequest) {
        MediaReadUrlResponse response = lifecycleService.getReadUrl(
                mediaId, jwt.getSubject(), isAdmin(jwt), expiresInSeconds);
        return ResponseEntity.ok(responseFactory.ok(ApiMessages.RETRIEVED, response, httpRequest));
    }

    @Operation(summary = "Local fallback upload sink when Supabase Storage is not configured")
    @PutMapping("/media/local/{bucket}/{*objectKey}")
    public ResponseEntity<Void> uploadLocalFallback(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable String bucket,
            @PathVariable String objectKey,
            @RequestBody(required = false) byte[] payload) {
        String cleanKey = objectKey.startsWith("/") ? objectKey.substring(1) : objectKey;
        lifecycleService.storeLocalFallbackObject(bucket, cleanKey, payload, jwt != null ? jwt.getSubject() : null);
        return ResponseEntity.ok().build();
    }

    @Operation(summary = "Local fallback read endpoint when Supabase Storage is not configured")
    @GetMapping("/media/local/{bucket}/{*objectKey}")
    public ResponseEntity<byte[]> readLocalFallback(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable String bucket,
            @PathVariable String objectKey) {
        String cleanKey = objectKey.startsWith("/") ? objectKey.substring(1) : objectKey;
        MediaLifecycleService.LocalFallbackObject object = lifecycleService.readLocalFallbackObject(
                bucket,
                cleanKey,
                jwt != null ? jwt.getSubject() : null,
                jwt != null && isAdmin(jwt));
        MediaType contentType;
        try {
            contentType = object.contentType() != null && !object.contentType().isBlank()
                    ? MediaType.parseMediaType(object.contentType())
                    : MediaType.APPLICATION_OCTET_STREAM;
        } catch (IllegalArgumentException ex) {
            contentType = MediaType.APPLICATION_OCTET_STREAM;
        }
        return ResponseEntity.ok().contentType(contentType).body(object.bytes());
    }

    @Operation(summary = "Admin dry-run or execution pass for orphaned media reconciliation")
    @PostMapping("/admin/media/reconcile-orphans")
    @PreAuthorize(RbacConstants.EXPR_ORG_REVIEW)
    public ResponseEntity<ApiResponse<ReconcileOrphansResponse>> reconcileOrphans(
            @RequestParam(defaultValue = "true") boolean dryRun,
            @RequestParam(required = false) String bucket,
            @RequestParam(required = false) String prefix,
            @RequestParam(required = false) Integer minAgeHours,
            HttpServletRequest httpRequest) {
        ReconcileOrphansResponse response = lifecycleService.reconcileOrphans(dryRun, bucket, prefix, minAgeHours);
        return ResponseEntity.ok(responseFactory.ok(ApiMessages.RETRIEVED, response, httpRequest));
    }

    private static boolean isAdmin(Jwt jwt) {
        return SupabaseJwtConverterSupport.hasAnyRoleOrPermission(
                jwt, new String[] { RbacConstants.ROLE_ADMIN }, RbacConstants.PERM_ADMIN_ALL);
    }
}
