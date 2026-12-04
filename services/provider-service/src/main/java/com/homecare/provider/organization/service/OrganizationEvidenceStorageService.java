package com.homecare.provider.organization.service;

import com.homecare.common.storage.SupabaseStorageClient;
import com.homecare.common.storage.SupabaseStorageClient.PresignedUploadResult;
import com.homecare.provider.config.ProviderOrganizationProperties;
import com.homecare.provider.config.SupabaseProperties;
import com.homecare.provider.organization.dto.OrganizationDtos.PresignedEvidenceUploadResponse;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class OrganizationEvidenceStorageService {

    private static final int PRESIGN_EXPIRES_IN_SECONDS = 900;
    private static final Set<String> ALLOWED_CONTENT_TYPES = Set.of(
            "application/pdf",
            "image/jpeg",
            "image/jpg",
            "image/png",
            "image/webp"
    );

    private final SupabaseStorageClient storageClient;
    private final String bucket;

    public OrganizationEvidenceStorageService(
            SupabaseProperties supabaseProperties,
            ProviderOrganizationProperties organizationProperties) {
        this.storageClient = new SupabaseStorageClient(
                supabaseProperties.getUrl(),
                supabaseProperties.getSecretKey());
        String configuredBucket = organizationProperties.getEvidenceBucket();
        this.bucket = configuredBucket == null || configuredBucket.isBlank()
                ? "organization-evidence"
                : configuredBucket.trim();
    }

    public PresignedEvidenceUploadResponse createPresignedUpload(
            String userId,
            String fileName,
            String contentType) {
        String normalizedContentType = SupabaseStorageClient.normalizeAndValidateContentType(
                contentType, ALLOWED_CONTENT_TYPES);
        String safeUserId = (userId == null || userId.isBlank())
                ? "anonymous"
                : userId.replaceAll("[^a-zA-Z0-9_-]", "_");
        String ext = SupabaseStorageClient.resolveExtension(normalizedContentType, fileName);
        String objectKey = "organizations/" + safeUserId + "/" + UUID.randomUUID() + ext;

        PresignedUploadResult result = storageClient.createPresignedUpload(
                bucket,
                objectKey,
                "/api/gateway/organizations/evidence/local/" + objectKey,
                PRESIGN_EXPIRES_IN_SECONDS);

        return new PresignedEvidenceUploadResponse(
                result.uploadUrl(),
                result.bucket(),
                result.objectKey(),
                result.token(),
                result.expiresInSeconds(),
                result.method(),
                result.localFallback());
    }

    public String createSignedReadUrl(String objectKey) {
        return createSignedReadUrl(null, objectKey);
    }

    /**
     * Generates a read URL using an explicit server-resolved bucket (falling back to the default
     * organization evidence bucket when legacy records have no stored bucket).
     */
    public String createSignedReadUrl(String bucketOverride, String objectKey) {
        String targetBucket = (bucketOverride == null || bucketOverride.isBlank())
                ? bucket
                : bucketOverride.trim();
        return storageClient.createSignedReadUrl(
                targetBucket,
                objectKey,
                "/api/gateway/organizations/evidence/local/" + objectKey,
                PRESIGN_EXPIRES_IN_SECONDS);
    }

    public void deleteObject(String objectKey) {
        storageClient.deleteObject(bucket, objectKey);
    }

    public boolean isConfigured() {
        return storageClient.isConfigured();
    }
}
