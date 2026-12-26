package com.homecare.commerce.controller;

import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.homecare.commerce.dto.CartDtos.AddCartItemRequest;
import com.homecare.commerce.dto.CartDtos.CartResponse;
import com.homecare.commerce.dto.CartDtos.SetCartInstallationRequest;
import com.homecare.commerce.dto.CartDtos.UpdateCartItemRequest;
import com.homecare.commerce.exception.CommerceErrorCode;
import com.homecare.commerce.service.CartDomainService;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.ActorContextResolver;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.ApiMessages;
import com.homecare.common.web.ApiResponse;
import com.homecare.common.web.EtagSupport;
import com.homecare.common.web.servlet.ServletApiResponseFactory;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/v1/cart")
@Validated
@RequiredArgsConstructor
public class CartController {

    private final CartDomainService cartService;
    private final ServletApiResponseFactory responseFactory;

    private static String customerId(Jwt jwt, String rawOrgId) {
        ActorContext actor = ActorContextResolver.resolvePersonalOnly(
                jwt, ActorContextResolver.parseOrganizationId(rawOrgId));
        if (!actor.globalRoles().isEmpty() && !actor.hasGlobalRole(RbacConstants.ROLE_CUSTOMER)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        return actor.userId();
    }

    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ResponseEntity<ApiResponse<Void>> handleOptimisticLockConflict(
            OptimisticLockingFailureException ex,
            HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(responseFactory.error(CommerceErrorCode.CART_VERSION_CONFLICT, null, request));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleCartIntegrityConflict(
            DataIntegrityViolationException ex,
            HttpServletRequest request) {
        if (isCartUniquenessConflict(ex)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(responseFactory.error(CommerceErrorCode.CART_VERSION_CONFLICT, null, request));
        }
        throw ex;
    }

    private static boolean isCartUniquenessConflict(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            String msg = cursor.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (lower.contains("uq_carts_customer")
                        || lower.contains("uq_cart_items")
                        || lower.contains("carts")
                        || lower.contains("cart_items")) {
                    return true;
                }
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private ResponseEntity<ApiResponse<CartResponse>> okWithEtag(CartResponse cart, HttpServletRequest request) {
        return ResponseEntity.ok()
                .header(HttpHeaders.ETAG, EtagSupport.format(cart.version()))
                .body(responseFactory.ok(ApiMessages.RETRIEVED, cart, request));
    }

    @GetMapping
    public ResponseEntity<ApiResponse<CartResponse>> getCart(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest request) {
        return okWithEtag(cartService.getCart(customerId(jwt, rawOrgId)), request);
    }

    @PostMapping("/items")
    public ResponseEntity<ApiResponse<CartResponse>> addItem(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @Valid @RequestBody AddCartItemRequest body,
            HttpServletRequest request) {
        return okWithEtag(cartService.addItem(customerId(jwt, rawOrgId), body), request);
    }

    @PatchMapping("/items/{itemId}")
    public ResponseEntity<ApiResponse<CartResponse>> updateItem(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @PathVariable UUID itemId,
            @Valid @RequestBody UpdateCartItemRequest body,
            HttpServletRequest request) {
        return okWithEtag(cartService.updateItem(customerId(jwt, rawOrgId), itemId, body), request);
    }

    @DeleteMapping("/items/{itemId}")
    public ResponseEntity<ApiResponse<CartResponse>> removeItem(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @PathVariable UUID itemId,
            @RequestParam(required = false) Long expectedVersion,
            HttpServletRequest request) {
        return okWithEtag(cartService.removeItem(customerId(jwt, rawOrgId), itemId, expectedVersion), request);
    }

    @DeleteMapping
    public ResponseEntity<ApiResponse<CartResponse>> clearCart(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @RequestParam(required = false) Long expectedVersion,
            HttpServletRequest request) {
        return okWithEtag(cartService.clearCart(customerId(jwt, rawOrgId), expectedVersion), request);
    }

    @PutMapping("/installation")
    public ResponseEntity<ApiResponse<CartResponse>> setInstallation(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @Valid @RequestBody SetCartInstallationRequest body,
            HttpServletRequest request) {
        return okWithEtag(cartService.setInstallation(customerId(jwt, rawOrgId), body), request);
    }

    @DeleteMapping("/installation")
    public ResponseEntity<ApiResponse<CartResponse>> clearInstallation(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @RequestParam(required = false) Long expectedVersion,
            HttpServletRequest request) {
        return okWithEtag(cartService.clearInstallation(customerId(jwt, rawOrgId), expectedVersion), request);
    }
}
