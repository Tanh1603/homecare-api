package com.homecare.booking.controller;

import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.service.BookingPaymentService;
import com.homecare.booking.service.BookingPaymentService.PaymentSummary;
import com.homecare.booking.service.BookingPaymentService.RecordPayment;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.ActorContextResolver;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.ApiMessages;
import com.homecare.common.web.ApiResponse;
import com.homecare.common.web.servlet.ServletApiResponseFactory;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/v1/bookings/{bookingId}/payments")
@RequiredArgsConstructor
public class BookingPaymentController {
    private final BookingPaymentService service;
    private final ProviderGrpcClientAdapter providerGrpcClient;
    private final ServletApiResponseFactory responses;

    @GetMapping
    public ResponseEntity<ApiResponse<PaymentSummary>> get(
            @PathVariable UUID bookingId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String orgId,
            HttpServletRequest http) {
        return ResponseEntity.ok(responses.ok(ApiMessages.RETRIEVED, service.get(actor(jwt, orgId), bookingId), http));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<PaymentSummary>> record(
            @PathVariable UUID bookingId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String orgId,
            @Valid @RequestBody RecordPayment input,
            HttpServletRequest http) {
        return ResponseEntity.ok(responses.ok(ApiMessages.RETRIEVED, service.record(actor(jwt, orgId), bookingId, input), http));
    }

    private ActorContext actor(Jwt jwt, String orgId) {
        return ActorContextResolver.resolve(jwt, ActorContextResolver.parseOrganizationId(orgId), providerGrpcClient);
    }
}
