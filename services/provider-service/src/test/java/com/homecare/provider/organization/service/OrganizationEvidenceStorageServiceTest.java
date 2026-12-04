package com.homecare.provider.organization.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.homecare.common.error.DomainException;
import com.homecare.provider.config.ProviderOrganizationProperties;
import com.homecare.provider.config.SupabaseProperties;
import com.homecare.provider.organization.dto.OrganizationDtos.PresignedEvidenceUploadResponse;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class OrganizationEvidenceStorageServiceTest {

    private static OrganizationEvidenceStorageService newService(
            String supabaseUrl, String secretKey, String bucket) {
        SupabaseProperties supabase = new SupabaseProperties();
        supabase.setUrl(supabaseUrl);
        supabase.setSecretKey(secretKey);
        ProviderOrganizationProperties orgProps = new ProviderOrganizationProperties();
        orgProps.setEvidenceBucket(bucket);
        return new OrganizationEvidenceStorageService(supabase, orgProps);
    }

    @Test
    void createPresignedUploadReturnsLocalFallbackWhenSupabaseNotConfigured() {
        OrganizationEvidenceStorageService service = newService(
                "https://placeholder.supabase.co",
                "placeholder-secret-key",
                "organization-evidence");

        PresignedEvidenceUploadResponse res = service.createPresignedUpload(
                "user-123", "business-license.pdf", "application/pdf");

        assertThat(res.localFallback()).isTrue();
        assertThat(res.method()).isEqualTo("PUT");
        assertThat(res.bucket()).isEqualTo("organization-evidence");
        assertThat(res.objectKey()).startsWith("organizations/user-123/").endsWith(".pdf");
        assertThat(res.uploadUrl()).isEqualTo("/api/gateway/organizations/evidence/local/" + res.objectKey());
    }

    @Test
    void createPresignedUploadRejectsUnsupportedContentType() {
        OrganizationEvidenceStorageService service = newService(
                "https://placeholder.supabase.co",
                "placeholder-secret-key",
                "organization-evidence");

        assertThatThrownBy(() -> service.createPresignedUpload(
                "user-123", "script.exe", "application/x-msdownload"))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("Unsupported file type");
    }

    @Test
    void createSignedReadUrlUsesExplicitStoredBucketWhenConfigured() throws Exception {
        AtomicReference<String> requestedPath = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requestedPath.set(exchange.getRequestURI().getPath());
            String relPath = exchange.getRequestURI().getPath().replaceFirst("^/storage/v1", "");
            byte[] body = ("{\"signedURL\":\"" + relPath + "?token=abc\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            OrganizationEvidenceStorageService service = newService(
                    baseUrl, "real-service-role-key", "organization-evidence");

            String signedCustom = service.createSignedReadUrl("private-docs", "orgs/u1/doc.pdf");
            assertThat(requestedPath.get()).isEqualTo("/storage/v1/object/sign/private-docs/orgs/u1/doc.pdf");
            assertThat(signedCustom).contains("/storage/v1/object/sign/private-docs/orgs/u1/doc.pdf");

            String signedDefault = service.createSignedReadUrl(null, "organizations/u1/doc.pdf");
            assertThat(requestedPath.get()).isEqualTo("/storage/v1/object/sign/organization-evidence/organizations/u1/doc.pdf");
            assertThat(signedDefault).contains("/storage/v1/object/sign/organization-evidence/organizations/u1/doc.pdf");
        } finally {
            server.stop(0);
        }
    }
}
