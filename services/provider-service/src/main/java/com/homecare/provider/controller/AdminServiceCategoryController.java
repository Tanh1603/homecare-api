package com.homecare.provider.controller;

import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.ApiMessages;
import com.homecare.common.web.ApiResponse;
import com.homecare.common.web.PageResponse;
import com.homecare.common.web.servlet.ServletApiResponseFactory;
import com.homecare.provider.service.ServiceCategoryService;
import com.homecare.provider.service.ServiceCategoryService.AdminServiceCategoryResponse;
import com.homecare.provider.service.ServiceCategoryService.CreateServiceCategoryRequest;
import com.homecare.provider.service.ServiceCategoryService.UpdateServiceCategoryRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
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
@RequestMapping("/api/v1/admin/service-categories")
@PreAuthorize(RbacConstants.EXPR_ORG_REVIEW)
@Validated
@RequiredArgsConstructor
public class AdminServiceCategoryController {

    private final ServiceCategoryService categoryService;
    private final ServletApiResponseFactory responseFactory;

    public record UpdateCategoryStatusRequest(@NotNull Boolean active, Long version) {}

    @GetMapping
    public ResponseEntity<ApiResponse<PageResponse<AdminServiceCategoryResponse>>> listCategories(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Boolean active,
            @RequestParam(defaultValue = PageResponse.DEFAULT_PAGE_STRING) int page,
            @RequestParam(defaultValue = PageResponse.DEFAULT_SIZE_STRING) int size,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                categoryService.listAdminCategories(q, active, page, size),
                request));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<AdminServiceCategoryResponse>> createCategory(
            @RequestBody CreateServiceCategoryRequest body,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(responseFactory.created(
                ApiMessages.CREATED,
                categoryService.createCategory(body, jwt.getSubject()),
                request));
    }

    @PatchMapping("/{id}")
    public ResponseEntity<ApiResponse<AdminServiceCategoryResponse>> updateCategory(
            @PathVariable UUID id,
            @RequestBody UpdateServiceCategoryRequest body,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.UPDATED,
                categoryService.updateCategory(id, body, jwt.getSubject()),
                request));
    }

    @PatchMapping("/{id}/status")
    public ResponseEntity<ApiResponse<AdminServiceCategoryResponse>> updateCategoryStatus(
            @PathVariable UUID id,
            @Valid @RequestBody UpdateCategoryStatusRequest body,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.UPDATED,
                categoryService.updateCategoryStatus(id, body.active(), body.version(), jwt.getSubject()),
                request));
    }
}
