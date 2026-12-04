package com.homecare.provider.controller;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.ActorContextResolver;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.ApiMessages;
import com.homecare.common.web.ApiResponse;
import com.homecare.common.web.servlet.ServletApiResponseFactory;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.organization.service.OrganizationDomainService;
import com.homecare.provider.organization.service.OrganizationEvidenceStorageService;
import com.homecare.provider.service.CredentialService;
import com.homecare.provider.service.CredentialService.AuthorizedTechnicianMedia;
import com.homecare.provider.service.CredentialService.CredentialHistoryResponse;
import com.homecare.provider.service.CredentialService.CredentialResponse;
import com.homecare.provider.service.CredentialService.UpsertCredentialRequest;
import com.homecare.provider.service.QualificationEligibilityService;
import com.homecare.provider.service.QualificationEligibilityService.CategoryEligibilityResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/technicians/me")
@RequiredArgsConstructor
public class TechnicianCredentialController {

    private final CredentialService credentialService;
    private final QualificationEligibilityService eligibilityService;
    private final ProviderMediaAdapter mediaAdapter;
    private final OrganizationEvidenceStorageService evidenceStorageService;
    private final ServletApiResponseFactory responseFactory;

    private static ActorContext resolvePersonalActor(Jwt jwt, String rawOrgId) {
        return ActorContextResolver.resolvePersonalOnly(jwt, ActorContextResolver.parseOrganizationId(rawOrgId));
    }

    @GetMapping("/credentials")
    public ResponseEntity<ApiResponse<List<CredentialResponse>>> listMyCredentials(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                credentialService.listMyTechnicianCredentials(resolvePersonalActor(jwt, rawOrgId)),
                request));
    }

    @GetMapping("/eligibility")
    public ResponseEntity<ApiResponse<List<CategoryEligibilityResponse>>> getMyEligibility(
            @RequestParam(required = false) String category,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest request) {
        Technician tech = credentialService.resolveMyTechnician(resolvePersonalActor(jwt, rawOrgId));
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                eligibilityService.evaluateTechnicianCategories(tech, category),
                request));
    }

    @PostMapping("/credentials/{credentialTypeId}")
    public ResponseEntity<ApiResponse<CredentialResponse>> submitMyCredential(
            @PathVariable UUID credentialTypeId,
            @RequestBody UpsertCredentialRequest body,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.UPDATED,
                credentialService.submitMyTechnicianCredential(
                        credentialTypeId, body, resolvePersonalActor(jwt, rawOrgId)),
                request));
    }

    @DeleteMapping("/credentials/{credentialId}")
    public ResponseEntity<Void> deleteMyCredential(
            @PathVariable UUID credentialId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId) {
        credentialService.deleteMyTechnicianCredential(credentialId, resolvePersonalActor(jwt, rawOrgId));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/credentials/{credentialId}/history")
    public ResponseEntity<ApiResponse<List<CredentialHistoryResponse>>> listMyCredentialHistory(
            @PathVariable UUID credentialId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                credentialService.listMyTechnicianCredentialHistory(
                        credentialId, resolvePersonalActor(jwt, rawOrgId)),
                request));
    }

    @GetMapping("/credentials/evidence/read-url")
    public ResponseEntity<ApiResponse<Map<String, String>>> createMyEvidenceReadUrl(
            @RequestParam(required = false) UUID mediaId,
            @RequestParam(required = false) String objectKey,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest request) {
        if (objectKey != null && !OrganizationDomainService.isSafeEvidenceObjectKey(objectKey)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Valid mediaId or objectKey is required.");
        }
        if (mediaId == null && objectKey == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Valid mediaId or objectKey is required.");
        }
        AuthorizedTechnicianMedia authMedia = credentialService.resolveMyTechnicianEvidenceAccess(
                resolvePersonalActor(jwt, rawOrgId), mediaId, objectKey);
        String signedUrl = mediaId != null
                ? mediaAdapter.getSignedReadUrl(mediaId, 900)
                : evidenceStorageService.createSignedReadUrl(authMedia.bucket(), objectKey);
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                Map.of("signedUrl", signedUrl != null ? signedUrl : ""),
                request));
    }
}
