package com.homecare.common.storage;

import static com.homecare.common.error.CommonErrorCode.VALIDATION_FAILED;

import com.homecare.common.error.DomainException;
import java.net.URI;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * Shared Supabase Storage client for presigned uploads, signed read URLs, and direct byte uploads.
 */
public class SupabaseStorageClient {

    private static final Logger log = LoggerFactory.getLogger(SupabaseStorageClient.class);

    /**
     * Supabase signed upload URLs (`POST /object/upload/sign/...`) remain valid for 2 hours.
     * Unconfirmed cancelled/expired uploads must not have storage deleted before this window elapses,
     * otherwise a delayed client PUT can recreate an untracked orphan object.
     */
    public static final int SIGNED_UPLOAD_URL_TTL_SECONDS = 7200;

    public record PresignedUploadResult(
            String uploadUrl,
            String bucket,
            String objectKey,
            String token,
            int expiresInSeconds,
            String method,
            boolean localFallback) {
    }

    public record FetchedObject(byte[] bytes, String contentType, long contentLength) {
    }

    private final RestClient restClient;
    private final String supabaseUrl;
    private final String secretKey;

    public SupabaseStorageClient(String supabaseUrl, String secretKey) {
        this(supabaseUrl, secretKey, RestClient.create());
    }

    SupabaseStorageClient(String supabaseUrl, String secretKey, RestClient restClient) {
        this.restClient = restClient;
        this.supabaseUrl = supabaseUrl == null ? "" : supabaseUrl.replaceAll("/+$", "");
        this.secretKey = secretKey == null ? "" : secretKey.trim();
    }

    public boolean isConfigured() {
        return !supabaseUrl.isBlank()
                && !supabaseUrl.contains("placeholder.supabase.co")
                && !secretKey.isBlank()
                && !"placeholder-secret-key".equals(secretKey);
    }

    public static String normalizeAndValidateContentType(String contentType, Set<String> allowedTypes) {
        String normalized = contentType == null ? "" : contentType.trim().toLowerCase();
        if (!allowedTypes.contains(normalized)) {
            throw new DomainException(
                    VALIDATION_FAILED,
                    "Unsupported file type: " + (normalized.isBlank() ? "<empty>" : normalized));
        }
        return normalized;
    }

    public static String resolveExtension(String contentType, String originalFilename) {
        return switch (contentType) {
            case "application/pdf" -> ".pdf";
            case "image/png" -> ".png";
            case "image/webp" -> ".webp";
            case "image/jpeg", "image/jpg" -> ".jpg";
            default -> {
                if (originalFilename != null && originalFilename.contains(".")) {
                    yield originalFilename.substring(originalFilename.lastIndexOf('.')).toLowerCase();
                }
                yield ".bin";
            }
        };
    }

    @SuppressWarnings("unchecked")
    public PresignedUploadResult createPresignedUpload(
            String bucket,
            String objectKey,
            String localFallbackUrl,
            int expiresInSeconds) {
        if (!isConfigured()) {
            return new PresignedUploadResult(
                    localFallbackUrl,
                    bucket,
                    objectKey,
                    "local-dev-token",
                    expiresInSeconds,
                    "PUT",
                    true);
        }
        try {
            return requestPresignedUpload(bucket, objectKey, expiresInSeconds);
        } catch (HttpClientErrorException ex) {
            String body = ex.getResponseBodyAsString();
            if (isMissingBucketError(body)) {
                ensureBucketExists(bucket, false);
                try {
                    return requestPresignedUpload(bucket, objectKey, expiresInSeconds);
                } catch (Exception retryEx) {
                    log.warn("Failed to create presigned upload URL after creating bucket {}/{}: {}",
                            bucket, objectKey, retryEx.getMessage());
                    throw new IllegalStateException("Failed to create presigned upload URL", retryEx);
                }
            }
            log.warn("Failed to create presigned upload URL for {}/{}: {}", bucket, objectKey, ex.getMessage());
            throw new IllegalStateException("Failed to create presigned upload URL", ex);
        } catch (Exception ex) {
            log.warn("Failed to create presigned upload URL for {}/{}: {}", bucket, objectKey, ex.getMessage());
            throw new IllegalStateException("Failed to create presigned upload URL", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private PresignedUploadResult requestPresignedUpload(
            String bucket,
            String objectKey,
            int expiresInSeconds) {
        Map<String, Object> response = restClient.post()
                .uri(URI.create(supabaseUrl + "/storage/v1/object/upload/sign/" + bucket + "/" + objectKey))
                .header("apikey", secretKey)
                .header("Authorization", "Bearer " + secretKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("upsert", false))
                .retrieve()
                .body(Map.class);
        if (response != null && response.get("url") instanceof String signedPath) {
            String uploadUrl = signedPath.startsWith("http")
                    ? signedPath
                    : supabaseUrl + "/storage/v1" + signedPath;
            String token = response.get("token") instanceof String t ? t : null;
            return new PresignedUploadResult(
                    uploadUrl, bucket, objectKey, token, expiresInSeconds, "PUT", false);
        }
        throw new IllegalStateException("Supabase storage did not return a signed upload URL.");
    }

    private static boolean isMissingBucketError(String body) {
        return body != null
                && (body.contains("The related resource does not exist") || body.contains("Bucket not found"));
    }

    private static boolean isMissingObjectError(HttpClientErrorException ex) {
        if (ex.getStatusCode().value() == 404) {
            return true;
        }
        String body = ex.getResponseBodyAsString();
        return body.contains("Object not found") || body.contains("not_found");
    }

    public void ensureBucketExists(String bucket, boolean isPublic) {
        try {
            restClient.post()
                    .uri(URI.create(supabaseUrl + "/storage/v1/bucket"))
                    .header("apikey", secretKey)
                    .header("Authorization", "Bearer " + secretKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("id", bucket, "name", bucket, "public", isPublic))
                    .retrieve()
                    .toBodilessEntity();
            log.info("Created missing Supabase storage bucket '{}' (public={})", bucket, isPublic);
        } catch (HttpClientErrorException.Conflict ignored) {
            // Bucket already exists concurrently.
        } catch (Exception ex) {
            log.warn("Could not auto-create Supabase storage bucket '{}': {}", bucket, ex.getMessage());
        }
    }

    public FetchedObject downloadObject(String bucket, String objectKey) {
        if (!isConfigured() || objectKey == null || objectKey.isBlank()) {
            return null;
        }
        try {
            ResponseEntity<byte[]> response = restClient.get()
                    .uri(URI.create(supabaseUrl + "/storage/v1/object/" + bucket + "/" + objectKey))
                    .header("apikey", secretKey)
                    .header("Authorization", "Bearer " + secretKey)
                    .retrieve()
                    .toEntity(byte[].class);
            byte[] bytes = response.getBody();
            if (bytes == null) {
                return null;
            }
            MediaType mediaType = response.getHeaders().getContentType();
            String contentType = mediaType != null ? mediaType.toString() : null;
            return new FetchedObject(bytes, contentType, bytes.length);
        } catch (HttpClientErrorException ex) {
            if (isMissingObjectError(ex)) {
                return null;
            }
            throw new IllegalStateException("Failed to download Supabase storage object " + bucket + "/" + objectKey, ex);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to download Supabase storage object " + bucket + "/" + objectKey, ex);
        }
    }

    public void uploadBytes(
            String bucket,
            String objectKey,
            byte[] bytes,
            String contentType,
            boolean isPublicBucket) {
        if (!isConfigured()) {
            return;
        }
        try {
            postObjectBytes(bucket, objectKey, bytes, contentType);
        } catch (HttpClientErrorException ex) {
            if (isMissingBucketError(ex.getResponseBodyAsString())) {
                ensureBucketExists(bucket, isPublicBucket);
                try {
                    postObjectBytes(bucket, objectKey, bytes, contentType);
                    return;
                } catch (Exception retryEx) {
                    throw new IllegalStateException(
                            "Failed to upload bytes after creating bucket " + bucket + "/" + objectKey, retryEx);
                }
            }
            throw new IllegalStateException("Failed to upload bytes to Supabase storage " + bucket + "/" + objectKey, ex);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to upload bytes to Supabase storage " + bucket + "/" + objectKey, ex);
        }
    }

    private void postObjectBytes(String bucket, String objectKey, byte[] bytes, String contentType) {
        restClient.post()
                .uri(URI.create(supabaseUrl + "/storage/v1/object/" + bucket + "/" + objectKey))
                .header("apikey", secretKey)
                .header("Authorization", "Bearer " + secretKey)
                .header("x-upsert", "false")
                .contentType(MediaType.parseMediaType(contentType))
                .body(bytes)
                .retrieve()
                .toBodilessEntity();
    }

    public String buildPublicUrl(String bucket, String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return null;
        }
        if (!isConfigured()) {
            return "/api/v1/media/local/" + bucket + "/" + objectKey;
        }
        return supabaseUrl + "/storage/v1/object/public/" + bucket + "/" + objectKey;
    }

    @SuppressWarnings("unchecked")
    public String createSignedReadUrl(
            String bucket,
            String objectKey,
            String localFallbackUrl,
            int expiresInSeconds) {
        if (!isConfigured()) {
            return localFallbackUrl;
        }
        try {
            Map<String, Object> body = restClient.post()
                    .uri(URI.create(supabaseUrl + "/storage/v1/object/sign/" + bucket + "/" + objectKey))
                    .header("apikey", secretKey)
                    .header("Authorization", "Bearer " + secretKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("expiresIn", expiresInSeconds))
                    .retrieve()
                    .body(Map.class);
            if (body != null && body.get("signedURL") instanceof String signedPath) {
                return signedPath.startsWith("http")
                        ? signedPath
                        : supabaseUrl + "/storage/v1" + signedPath;
            }
        } catch (Exception ex) {
            log.warn("Failed to sign read URL for {}/{}: {}", bucket, objectKey, ex.getMessage());
        }
        return null;
    }

    public void deleteObject(String bucket, String objectKey) {
        try {
            deleteObjectOrThrow(bucket, objectKey);
        } catch (Exception ex) {
            log.warn("Failed to delete Supabase storage object {}/{}: {}", bucket, objectKey, ex.getMessage());
        }
    }

    public void deleteObjectOrThrow(String bucket, String objectKey) {
        if (!isConfigured() || objectKey == null || objectKey.isBlank()) {
            return;
        }
        try {
            restClient.delete()
                    .uri(URI.create(supabaseUrl + "/storage/v1/object/" + bucket + "/" + objectKey))
                    .header("apikey", secretKey)
                    .header("Authorization", "Bearer " + secretKey)
                    .retrieve()
                    .toBodilessEntity();
        } catch (HttpClientErrorException ex) {
            if (isMissingObjectError(ex)) {
                return;
            }
            throw new IllegalStateException("Failed to delete Supabase storage object " + bucket + "/" + objectKey, ex);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to delete Supabase storage object " + bucket + "/" + objectKey, ex);
        }
    }
}
