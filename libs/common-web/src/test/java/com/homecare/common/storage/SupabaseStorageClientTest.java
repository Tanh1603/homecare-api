package com.homecare.common.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.homecare.common.error.DomainException;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class SupabaseStorageClientTest {

    @Test
    void returnsLocalFallbackWhenPlaceholderCredentialsAreUsed() {
        SupabaseStorageClient client = new SupabaseStorageClient(
                "https://placeholder.supabase.co",
                "placeholder-secret-key");

        assertThat(client.isConfigured()).isFalse();
        var result = client.createPresignedUpload(
                "service-images",
                "services/123/photo.webp",
                "/api/gateway/services/local/photo.webp",
                600);
        assertThat(result.localFallback()).isTrue();
        assertThat(result.uploadUrl()).isEqualTo("/api/gateway/services/local/photo.webp");
        assertThat(result.method()).isEqualTo("PUT");
        assertThat(client.buildPublicUrl("public-catalog", "CATALOG_PRODUCT_IMAGE/a.png"))
                .isEqualTo("/api/v1/media/local/public-catalog/CATALOG_PRODUCT_IMAGE/a.png");
    }

    @Test
    void validatesContentTypeAndResolvesExtension() {
        assertThat(SupabaseStorageClient.normalizeAndValidateContentType(
                " IMAGE/PNG ", Set.of("image/png", "image/jpeg")))
                .isEqualTo("image/png");
        assertThat(SupabaseStorageClient.resolveExtension("image/webp", "pic.bin"))
                .isEqualTo(".webp");

        assertThatThrownBy(() -> SupabaseStorageClient.normalizeAndValidateContentType(
                "application/zip", Set.of("image/png")))
                .isInstanceOf(DomainException.class);
    }

    @Test
    void supportsDownloadUploadWithoutOverwriteAndIdempotentDelete() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SupabaseStorageClient client = new SupabaseStorageClient(
                "https://example.supabase.co",
                "service-role-secret",
                builder.build());

        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(
                        "https://example.supabase.co/storage/v1/object/media-staging/item.png"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.method(HttpMethod.GET))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(
                        new byte[]{1, 2, 3}, MediaType.IMAGE_PNG));

        var downloaded = client.downloadObject("media-staging", "item.png");
        assertThat(downloaded).isNotNull();
        assertThat(downloaded.bytes()).containsExactly(1, 2, 3);
        server.verify();
        server.reset();

        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(
                        "https://example.supabase.co/storage/v1/object/public-catalog/pub.png"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.method(HttpMethod.POST))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header("x-upsert", "false"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess());

        client.uploadBytes("public-catalog", "pub.png", new byte[]{1, 2, 3}, "image/png", true);
        assertThat(client.buildPublicUrl("public-catalog", "pub.png"))
                .isEqualTo("https://example.supabase.co/storage/v1/object/public/public-catalog/pub.png");
        server.verify();
        server.reset();

        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(
                        "https://example.supabase.co/storage/v1/object/media-staging/missing.png"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.method(HttpMethod.DELETE))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withStatus(HttpStatus.NOT_FOUND));

        client.deleteObjectOrThrow("media-staging", "missing.png");
        server.verify();
        server.reset();

        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(
                        "https://example.supabase.co/storage/v1/object/media-staging/fail.png"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.method(HttpMethod.DELETE))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withServerError());

        assertThatThrownBy(() -> client.deleteObjectOrThrow("media-staging", "fail.png"))
                .isInstanceOf(IllegalStateException.class);
        server.verify();
    }
}
