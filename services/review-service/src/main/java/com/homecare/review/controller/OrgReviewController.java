package com.homecare.review.controller;

import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.ActorContextResolver;
import com.homecare.common.security.OrganizationMembershipVerifier;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.ApiMessages;
import com.homecare.common.web.ApiResponse;
import com.homecare.common.web.PageResponse;
import com.homecare.common.web.servlet.ServletApiResponseFactory;
import com.homecare.review.dto.ReviewDtos.PublicReviewResponse;
import com.homecare.review.dto.ReviewDtos.RatingSummaryResponse;
import com.homecare.review.security.ReviewAccessPolicy;
import com.homecare.review.service.ReviewDomainService;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;

/**
 * Organization-scoped read-only review endpoints. Authenticates external callers via Supabase JWT,
 * validates org membership via OrganizationMembershipVerifier, and delegates target ownership checks
 * to ReviewDomainService over internal gRPC + Workload Token.
 */
@RestController
@RequestMapping("/api/v1/org/reviews")
@Validated
@RequiredArgsConstructor
public class OrgReviewController {

    private final ReviewDomainService service;
    private final ReviewAccessPolicy accessPolicy;
    private final OrganizationMembershipVerifier membershipVerifier;
    private final ServletApiResponseFactory responseFactory;

    private ActorContext resolveOrgActor(Jwt jwt, String rawOrgId) {
        UUID orgId = ActorContextResolver.parseOrganizationId(rawOrgId);
        if (orgId == null) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                    "X-Organization-Id header is required.");
        }
        ActorContext actor = ActorContextResolver.resolve(jwt, orgId, membershipVerifier);
        accessPolicy.assertCanReadOrgReviews(actor);
        return actor;
    }

    @GetMapping("/service")
    public ResponseEntity<ApiResponse<PageResponse<PublicReviewResponse>>> listOrgServiceReviews(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @RequestParam(required = false) UUID providerId,
            @RequestParam(required = false) Integer rating,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = PageResponse.DEFAULT_PAGE_STRING) int page,
            @RequestParam(defaultValue = PageResponse.DEFAULT_SIZE_STRING) int size,
            HttpServletRequest httpRequest) {
        ActorContext actor = resolveOrgActor(jwt, rawOrgId);
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.orgServiceReviewsForOrganization(actor.organizationId(), providerId, rating, q, page, size),
                httpRequest));
    }

    @GetMapping("/service/summary")
    public ResponseEntity<ApiResponse<RatingSummaryResponse>> getOrgServiceReviewSummary(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @RequestParam(required = false) UUID providerId,
            HttpServletRequest httpRequest) {
        ActorContext actor = resolveOrgActor(jwt, rawOrgId);
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.orgServiceRatingSummaryForOrganization(actor.organizationId(), providerId),
                httpRequest));
    }

    @GetMapping("/products")
    public ResponseEntity<ApiResponse<PageResponse<PublicReviewResponse>>> listOrgProductReviews(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @RequestParam(required = false) UUID productId,
            @RequestParam(required = false) Integer rating,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = PageResponse.DEFAULT_PAGE_STRING) int page,
            @RequestParam(defaultValue = PageResponse.DEFAULT_SIZE_STRING) int size,
            HttpServletRequest httpRequest) {
        ActorContext actor = resolveOrgActor(jwt, rawOrgId);
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.orgProductReviewsForOrganization(actor.organizationId(), productId, rating, q, page, size),
                httpRequest));
    }

    @GetMapping("/products/summary")
    public ResponseEntity<ApiResponse<RatingSummaryResponse>> getOrgProductReviewSummary(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @RequestParam(required = false) UUID productId,
            HttpServletRequest httpRequest) {
        ActorContext actor = resolveOrgActor(jwt, rawOrgId);
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.orgProductRatingSummaryForOrganization(actor.organizationId(), productId),
                httpRequest));
    }
}
