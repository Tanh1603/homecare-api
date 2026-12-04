package com.homecare.provider.controller;

import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.ApiMessages;
import com.homecare.common.web.ApiResponse;
import com.homecare.common.web.servlet.ServletApiResponseFactory;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.service.CredentialService;
import com.homecare.provider.service.CredentialService.AdminTechnicianCredentialsGroup;
import com.homecare.provider.service.CredentialService.CredentialHistoryResponse;
import com.homecare.provider.service.CredentialService.CredentialResponse;
import com.homecare.provider.service.CredentialService.CredentialTypeResponse;
import com.homecare.provider.service.CredentialService.SaveCredentialTypeRequest;
import com.homecare.provider.service.QualificationEligibilityService;
import com.homecare.provider.service.QualificationEligibilityService.CategoryEligibilityResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin")
@PreAuthorize(RbacConstants.EXPR_ORG_REVIEW)
@Validated
@RequiredArgsConstructor
public class AdminCredentialController {

    private final CredentialService credentialService;
    private final QualificationEligibilityService eligibilityService;
    private final ServletApiResponseFactory responseFactory;

    public record VerifyCredentialRequest(
            @NotNull CredentialStatus decision,
            String reason) {}

    @GetMapping("/credential-types")
    public ResponseEntity<ApiResponse<List<CredentialTypeResponse>>> listCredentialTypes(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Boolean active,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                credentialService.listCredentialTypes(q, active),
                request));
    }

    @PostMapping("/credential-types")
    public ResponseEntity<ApiResponse<CredentialTypeResponse>> createCredentialType(
            @RequestBody SaveCredentialTypeRequest body,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(responseFactory.created(
                ApiMessages.CREATED,
                credentialService.createCredentialType(body, jwt.getSubject()),
                request));
    }

    @PatchMapping("/credential-types/{id}")
    public ResponseEntity<ApiResponse<CredentialTypeResponse>> updateCredentialType(
            @PathVariable UUID id,
            @RequestBody SaveCredentialTypeRequest body,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.UPDATED,
                credentialService.updateCredentialType(id, body, jwt.getSubject()),
                request));
    }

    @GetMapping("/providers/{providerId}/credentials")
    public ResponseEntity<ApiResponse<List<CredentialResponse>>> listProviderCredentials(
            @PathVariable UUID providerId,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                credentialService.listAdminProviderCredentials(providerId),
                request));
    }

    @GetMapping("/providers/{providerId}/technician-credentials")
    public ResponseEntity<ApiResponse<List<AdminTechnicianCredentialsGroup>>> listProviderTechnicianCredentials(
            @PathVariable UUID providerId,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                credentialService.listAdminProviderTechnicianCredentials(providerId),
                request));
    }

    @GetMapping("/providers/{providerId}/eligibility")
    public ResponseEntity<ApiResponse<List<CategoryEligibilityResponse>>> listProviderEligibility(
            @PathVariable UUID providerId,
            @RequestParam(required = false) String category,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                eligibilityService.evaluateAllCategories(providerId, category),
                request));
    }

    @PostMapping("/credentials/{credentialId}/verify")
    public ResponseEntity<ApiResponse<CredentialResponse>> verifyCredential(
            @PathVariable UUID credentialId,
            @Valid @RequestBody VerifyCredentialRequest body,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.UPDATED,
                credentialService.verifyCredential(credentialId, body.decision(), body.reason(), jwt.getSubject()),
                request));
    }

    @GetMapping("/credentials/{credentialId}/history")
    public ResponseEntity<ApiResponse<List<CredentialHistoryResponse>>> listCredentialHistory(
            @PathVariable UUID credentialId,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                credentialService.listAdminCredentialHistory(credentialId),
                request));
    }
}
