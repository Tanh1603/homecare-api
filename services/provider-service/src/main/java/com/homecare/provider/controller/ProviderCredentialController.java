package com.homecare.provider.controller;

import com.homecare.common.security.ActorContext;
import com.homecare.common.security.ActorContextResolver;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.ApiMessages;
import com.homecare.common.web.ApiResponse;
import com.homecare.common.web.servlet.ServletApiResponseFactory;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.security.ProviderAccessPolicy;
import com.homecare.provider.service.CredentialService;
import com.homecare.provider.service.CredentialService.CredentialHistoryResponse;
import com.homecare.provider.service.CredentialService.CredentialResponse;
import com.homecare.provider.service.CredentialService.UpsertCredentialRequest;
import com.homecare.provider.service.QualificationEligibilityService;
import com.homecare.provider.service.QualificationEligibilityService.CategoryEligibilityResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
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
@RequestMapping("/api/v1/providers/current")
@RequiredArgsConstructor
public class ProviderCredentialController {

    private final CredentialService credentialService;
    private final QualificationEligibilityService eligibilityService;
    private final ProviderAccessPolicy accessPolicy;
    private final ServletApiResponseFactory responseFactory;

    private ActorContext resolveActor(Jwt jwt, String rawOrgId) {
        return ActorContextResolver.resolve(jwt, ActorContextResolver.parseOrganizationId(rawOrgId), accessPolicy);
    }

    @GetMapping("/credentials")
    public ResponseEntity<ApiResponse<List<CredentialResponse>>> listCurrentCredentials(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest request) {
        ActorContext actor = resolveActor(jwt, rawOrgId);
        CredentialService.requireOrgServiceManager(actor);
        List<CredentialResponse> items = credentialService.listCurrentOrgCredentials(actor.organizationId());
        return ResponseEntity.ok(responseFactory.ok(ApiMessages.RETRIEVED, items, request));
    }

    @PostMapping("/credentials/{credentialTypeId}")
    public ResponseEntity<ApiResponse<CredentialResponse>> submitCredential(
            @PathVariable UUID credentialTypeId,
            @RequestBody UpsertCredentialRequest body,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.UPDATED,
                credentialService.submitOrgCredential(credentialTypeId, body, resolveActor(jwt, rawOrgId)),
                request));
    }

    @DeleteMapping("/credentials/{credentialId}")
    public ResponseEntity<Void> deleteCredential(
            @PathVariable UUID credentialId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId) {
        credentialService.deleteOrgCredential(credentialId, resolveActor(jwt, rawOrgId));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/credentials/{credentialId}/history")
    public ResponseEntity<ApiResponse<List<CredentialHistoryResponse>>> listCredentialHistory(
            @PathVariable UUID credentialId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                credentialService.listCurrentOrgCredentialHistory(credentialId, resolveActor(jwt, rawOrgId)),
                request));
    }

    @GetMapping("/eligibility")
    public ResponseEntity<ApiResponse<List<CategoryEligibilityResponse>>> getEligibility(
            @RequestParam(required = false) String category,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest request) {
        ActorContext actor = resolveActor(jwt, rawOrgId);
        CredentialService.requireOrgServiceManager(actor);
        List<CategoryEligibilityResponse> items = eligibilityService.evaluateAllCategories(
                actor.organizationId(), category);
        return ResponseEntity.ok(responseFactory.ok(ApiMessages.RETRIEVED, items, request));
    }

    @GetMapping("/technicians/{technicianId}/credentials")
    public ResponseEntity<ApiResponse<List<CredentialResponse>>> listTechnicianCredentials(
            @PathVariable UUID technicianId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                credentialService.listOrgTechnicianCredentials(technicianId, resolveActor(jwt, rawOrgId)),
                request));
    }

    @PostMapping("/technicians/{technicianId}/credentials/{credentialTypeId}")
    public ResponseEntity<ApiResponse<CredentialResponse>> submitTechnicianCredential(
            @PathVariable UUID technicianId,
            @PathVariable UUID credentialTypeId,
            @RequestBody UpsertCredentialRequest body,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.UPDATED,
                credentialService.submitOrgTechnicianCredential(
                        technicianId, credentialTypeId, body, resolveActor(jwt, rawOrgId)),
                request));
    }

    @DeleteMapping("/technicians/{technicianId}/credentials/{credentialId}")
    public ResponseEntity<Void> deleteTechnicianCredential(
            @PathVariable UUID technicianId,
            @PathVariable UUID credentialId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId) {
        credentialService.deleteOrgTechnicianCredential(technicianId, credentialId, resolveActor(jwt, rawOrgId));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/technicians/{technicianId}/credentials/{credentialId}/history")
    public ResponseEntity<ApiResponse<List<CredentialHistoryResponse>>> listTechnicianCredentialHistory(
            @PathVariable UUID technicianId,
            @PathVariable UUID credentialId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                credentialService.listOrgTechnicianCredentialHistory(
                        technicianId, credentialId, resolveActor(jwt, rawOrgId)),
                request));
    }

    @GetMapping("/technicians/{technicianId}/eligibility")
    public ResponseEntity<ApiResponse<List<CategoryEligibilityResponse>>> getTechnicianEligibility(
            @PathVariable UUID technicianId,
            @RequestParam(required = false) String category,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest request) {
        Technician tech = credentialService.resolveTechnicianForOrg(technicianId, resolveActor(jwt, rawOrgId));
        List<CategoryEligibilityResponse> items = eligibilityService.evaluateTechnicianCategories(tech, category);
        return ResponseEntity.ok(responseFactory.ok(ApiMessages.RETRIEVED, items, request));
    }
}
