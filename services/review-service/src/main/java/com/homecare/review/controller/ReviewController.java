package com.homecare.review.controller;

import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.homecare.common.security.ActorContext;
import com.homecare.common.security.ActorContextResolver;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.security.SupabaseJwtConverterSupport;
import com.homecare.common.web.ApiMessages;
import com.homecare.common.web.ApiResponse;
import com.homecare.common.web.EtagSupport;
import com.homecare.common.web.PageResponse;
import com.homecare.common.web.servlet.ServletApiResponseFactory;
import com.homecare.review.dto.ReviewDtos.CreateProductReviewRequest;
import com.homecare.review.dto.ReviewDtos.CreateServiceReviewRequest;
import com.homecare.review.dto.ReviewDtos.PublicReviewResponse;
import com.homecare.review.dto.ReviewDtos.RatingSummaryResponse;
import com.homecare.review.dto.ReviewDtos.ReviewResponse;
import com.homecare.review.dto.ReviewDtos.ServiceReviewEligibilityResponse;
import com.homecare.review.dto.ReviewDtos.UpdateReviewRequest;
import com.homecare.review.security.ReviewAccessPolicy;
import com.homecare.review.service.ReviewDomainService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/v1")
@Validated
@RequiredArgsConstructor
public class ReviewController {

    private final ReviewDomainService service;
    private final ReviewAccessPolicy accessPolicy;
    private final ServletApiResponseFactory responseFactory;

    @PatchMapping("/products/{productId}/reviews/{reviewId}")
    public ResponseEntity<ApiResponse<ReviewResponse>> updateProductReview(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @PathVariable UUID productId,
            @PathVariable UUID reviewId,
            @Valid @RequestBody UpdateReviewRequest input,
            HttpServletRequest request) {
        ActorContext actor = resolvePersonal(jwt, rawOrgId);
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.UPDATED, service.updateProductReview(actor.userId(), productId, reviewId, input), request));
    }

    @DeleteMapping("/products/{productId}/reviews/{reviewId}")
    public ResponseEntity<Void> deleteProductReview(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @PathVariable UUID productId,
            @PathVariable UUID reviewId) {
        ActorContext actor = resolvePersonal(jwt, rawOrgId);
        service.deleteProductReview(actor.userId(), productId, reviewId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/service-reviews/eligibility/{bookingId}")
    public ResponseEntity<ApiResponse<ServiceReviewEligibilityResponse>> checkServiceReviewEligibility(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @PathVariable UUID bookingId,
            HttpServletRequest httpRequest) {
        ActorContext actor = resolvePersonal(jwt, rawOrgId);
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.checkServiceReviewEligibility(actor.userId(), bookingId),
                httpRequest));
    }

    @PostMapping("/service-reviews")
    public ResponseEntity<ApiResponse<ReviewResponse>> createServiceReview(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @Valid @RequestBody CreateServiceReviewRequest request,
            HttpServletRequest httpRequest) {
        ActorContext actor = resolvePersonal(jwt, rawOrgId);
        String authorName = SupabaseJwtConverterSupport.extractDisplayName(jwt);
        ReviewResponse created = service.createServiceReview(actor.userId(), authorName, request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .header(HttpHeaders.ETAG, EtagSupport.format(created.version()))
                .body(responseFactory.created(ApiMessages.CREATED, created, httpRequest));
    }

    @PatchMapping("/service-reviews/{reviewId}")
    public ResponseEntity<ApiResponse<ReviewResponse>> updateServiceReview(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @PathVariable UUID reviewId,
            @Valid @RequestBody UpdateReviewRequest request,
            HttpServletRequest httpRequest) {
        ActorContext actor = resolvePersonal(jwt, rawOrgId);
        ReviewResponse updated = service.updateServiceReview(actor.userId(), reviewId, ifMatch, request);
        return ResponseEntity.ok()
                .header(HttpHeaders.ETAG, EtagSupport.format(updated.version()))
                .body(responseFactory.ok(ApiMessages.UPDATED, updated, httpRequest));
    }

    @DeleteMapping("/service-reviews/{reviewId}")
    public ResponseEntity<Void> deleteServiceReview(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @PathVariable UUID reviewId) {
        ActorContext actor = resolvePersonal(jwt, rawOrgId);
        service.deleteServiceReview(actor.userId(), reviewId, ifMatch);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/service-reviews/by-booking/{bookingId}")
    public ResponseEntity<ApiResponse<ReviewResponse>> getServiceReviewByBooking(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @PathVariable UUID bookingId,
            HttpServletRequest httpRequest) {
        ActorContext actor = resolvePersonal(jwt, rawOrgId);
        ReviewResponse found = service.getServiceReviewByBooking(actor.userId(), bookingId);
        return ResponseEntity.ok()
                .header(HttpHeaders.ETAG, EtagSupport.format(found.version()))
                .body(responseFactory.ok(ApiMessages.RETRIEVED, found, httpRequest));
    }

    @GetMapping("/providers/{providerId}/service-reviews")
    public ResponseEntity<ApiResponse<PageResponse<PublicReviewResponse>>> listProviderReviews(
            @PathVariable UUID providerId,
            @RequestParam(required = false) Integer rating,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = PageResponse.DEFAULT_PAGE_STRING) int page,
            @RequestParam(defaultValue = PageResponse.DEFAULT_SIZE_STRING) int size,
            HttpServletRequest httpRequest) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.providerReviewsPage(providerId, rating, q, page, size),
                httpRequest));
    }

    @GetMapping("/providers/{providerId}/service-reviews/summary")
    public ResponseEntity<ApiResponse<RatingSummaryResponse>> getProviderReviewSummary(
            @PathVariable UUID providerId,
            HttpServletRequest httpRequest) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.providerRatingSummary(providerId),
                httpRequest));
    }

    @PostMapping("/products/{productId}/reviews")
    public ResponseEntity<ApiResponse<ReviewResponse>> createProductReview(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @PathVariable UUID productId,
            @Valid @RequestBody CreateProductReviewRequest request,
            HttpServletRequest httpRequest) {
        ActorContext actor = resolvePersonal(jwt, rawOrgId);
        String authorName = SupabaseJwtConverterSupport.extractDisplayName(jwt);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(responseFactory.created(
                        ApiMessages.CREATED,
                        service.createProductReview(actor.userId(), authorName, productId, request),
                        httpRequest));
    }

    private ActorContext resolvePersonal(Jwt jwt, String rawOrgId) {
        ActorContext actor = ActorContextResolver.resolvePersonalOnly(jwt, ActorContextResolver.parseOrganizationId(rawOrgId));
        accessPolicy.assertCanMutatePersonalReview(actor);
        return actor;
    }

    @GetMapping("/products/{productId}/reviews")
    public ResponseEntity<ApiResponse<PageResponse<PublicReviewResponse>>> listProductReviews(
            @PathVariable UUID productId,
            @RequestParam(required = false) Integer rating,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = PageResponse.DEFAULT_PAGE_STRING) int page,
            @RequestParam(defaultValue = PageResponse.DEFAULT_SIZE_STRING) int size,
            HttpServletRequest httpRequest) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.productReviewsPage(productId, rating, q, page, size),
                httpRequest));
    }

    @GetMapping("/products/{productId}/reviews/summary")
    public ResponseEntity<ApiResponse<RatingSummaryResponse>> getProductReviewSummary(
            @PathVariable UUID productId,
            HttpServletRequest httpRequest) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.productRatingSummary(productId),
                httpRequest));
    }
}
