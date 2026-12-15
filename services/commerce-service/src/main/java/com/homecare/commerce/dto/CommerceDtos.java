package com.homecare.commerce.dto;

import com.homecare.commerce.entity.DeviceEligibility;
import com.homecare.commerce.entity.ProductType;
import com.homecare.commerce.entity.WarrantyStartTrigger;
import jakarta.validation.constraints.NotNull;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import lombok.AccessLevel;
import lombok.Builder;
import lombok.NoArgsConstructor;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class CommerceDtos {
    public record ProductInput(UUID merchantId,
            @Pattern(regexp = ".*\\S.*") @Size(max = 255) String sku,
            @Pattern(regexp = ".*\\S.*") @Size(max = 255) String name,
            @Pattern(regexp = ".*\\S.*") @Size(max = 255) String category,
            @Pattern(regexp = ".*\\S.*") @Size(max = 255) String brand,
            ProductType productType,
            @PositiveOrZero Integer warrantyMonths,
            @PositiveOrZero Integer returnWindowDays,
            @Size(max = 1500) String description,
            @Size(max = 255) String imageUrl,
            @Positive Long unitPrice,
            @Pattern(regexp = "ACTIVE|INACTIVE") String status,
            @Size(max = 255) String model,
            DeviceEligibility deviceEligibility,
            WarrantyStartTrigger warrantyStartTrigger,
            Boolean installable,
            @Size(max = 255) String defaultInstallCategory,
            UUID imageMediaId) {
    }
    public record InventoryInput(@NotNull @Min(0) Integer availableQty) {}


    @Builder
    public record ProductResponse(
            UUID id,
            UUID merchantId,
            String merchantName,
            String sku,
            String name,
            String category,
            String brand,
            String productType,
            int warrantyMonths,
            int returnWindowDays,
            String description,
            String imageUrl,
            long unitPrice,
            int availableQty,
            int reservedQty,
            String status,
            String model,
            String deviceEligibility,
            String warrantyStartTrigger,
            boolean installable,
            String defaultInstallCategory,
            UUID imageMediaId,
            double ratingAvg,
            int reviewCount) {
    }

    @Builder
    public record OrderLineRequest(
            @NotNull UUID productId,
            @Min(1) int quantity,
            UUID targetDeviceId,
            String partSource,
            Boolean acknowledgeUnknownCompatibility) {
        public OrderLineRequest(UUID productId, int quantity) {
            this(productId, quantity, null, null, null);
        }
    }

    @Builder
    public record CreateOrderRequest(
            @NotEmpty List<@Valid OrderLineRequest> items,
            String shippingAddress,
            UUID shippingAddressId,
            UUID installOfferingId,
            UUID serviceAddressId,
            Instant preferredInstallStart,
            UUID installProviderId,
            Boolean installConsentAccepted,
            String installConsentVersion,
            UUID bookingId,
            String paymentMethod) {
        public CreateOrderRequest(List<OrderLineRequest> items, String shippingAddress) {
            this(items, shippingAddress, null, null, null, null, null, null, null, null, null);
        }

        public CreateOrderRequest(
                List<OrderLineRequest> items,
                String shippingAddress,
                UUID shippingAddressId,
                UUID installOfferingId,
                UUID serviceAddressId,
                Instant preferredInstallStart,
                UUID installProviderId,
                Boolean installConsentAccepted,
                String installConsentVersion,
                UUID bookingId) {
            this(items, shippingAddress, shippingAddressId, installOfferingId, serviceAddressId,
                    preferredInstallStart, installProviderId, installConsentAccepted, installConsentVersion,
                    bookingId, null);
        }
    }

    public record CommerceCapabilitiesResponse(
            boolean codEnabled,
            boolean manualRefundClaimEnabled) {
    }

    public record DeliveryFailedReturnRequest(
            @NotBlank String condition,
            @NotBlank String reason) {
    }

    public record DeliverCodOrderRequest(
            @NotNull @Min(0) Long collectedAmount,
            String note) {
    }

    public record UpdateInstallationConsentRequest(
            UUID newInstallOfferingId,
            UUID newProviderId,
            boolean accepted,
            String consentVersion) {
    }

    public record ShippingAddressSnapshotResponse(
            UUID addressId,
            String recipientName,
            String phoneNumber,
            String addressLine,
            String wardCode,
            String wardName,
            String provinceCode,
            String provinceName,
            String formattedAddress,
            Double latitude,
            Double longitude) {
    }

    public record FulfillOrderLineRequest(
            Integer quantity,
            List<String> unitKeys) {
    }

    @Builder
    public record OrderLineResponse(
            UUID id,
            UUID productId,
            String productName,
            int quantity,
            long unitPrice,
            long lineTotal,
            String fulfillmentStatus,
            UUID targetDeviceId,
            int deliveredQuantity,
            List<String> deliveredUnitKeys,
            String compatibilityStatus,
            boolean compatibilityAcknowledged) {
    }

    public record CreatePaymentAttemptRequest(
            String returnUrl) {
    }

    public record PaymentAttemptResponse(
            UUID id,
            UUID orderId,
            String txnRef,
            String provider,
            long amount,
            String status,
            String paymentUrl,
            Instant createdAt) {
    }

    @Builder
    public record OrderResponse(
            UUID id,
            String buyerProfileId,
            String buyerName,
            UUID merchantId,
            String shippingAddress,
            long totalAmount,
            String status,
            String paymentStatus,
            String paymentMethod,
            Instant dispatchedAt,
            Long codCollectedAmount,
            Instant codCollectedAt,
            String deliveryFailureReason,
            String deliveryFailureCondition,
            Instant quoteExpiresAt,
            Long version,
            Instant createdAt,
            Instant updatedAt,
            List<OrderLineResponse> lines,
            List<PaymentAttemptResponse> paymentAttempts,
            ShippingAddressSnapshotResponse shippingAddressSnapshot,
            UUID installOfferingId,
            UUID installProviderId,
            long installAmount,
            boolean installConsentAccepted,
            boolean installProductReady,
            String installEntitlementStatus,
            UUID installBookingId,
            UUID installOrderLineId) {
    }

    public record CreateOrderReturnRequest(
            @NotBlank String returnType,
            @Min(1) int quantity,
            @NotBlank String reason,
            List<String> unitKeys) {
        public CreateOrderReturnRequest(String returnType, int quantity, String reason) {
            this(returnType, quantity, reason, null);
        }
    }

    public record ResolveOrderReturnRequest(
            @NotBlank String action,
            String resolutionNote) {
    }

    public record ReceiveOrderReturnRequest(
            @NotBlank String condition,
            String inspectionNote) {
    }

    public record TakeoverManualRefundRequest(
            @NotNull Boolean statementChecked,
            @NotBlank String note,
            @NotNull Long expectedClaimVersion) {
    }

    public record ConfirmManualRefundRequest(
            String reference,
            String note,
            String refundMethod,
            UUID proofMediaId,
            Long claimVersion) {
        public ConfirmManualRefundRequest(String reference, String note) {
            this(reference, note, null, null, null);
        }
    }

    @Builder
    public record OrderReturnResponse(
            UUID id,
            UUID orderId,
            UUID orderLineId,
            UUID productId,
            String productName,
            String buyerProfileId,
            String buyerName,
            UUID organizationId,
            String returnType,
            int quantity,
            String reason,
            String status,
            String resolutionNote,
            Instant createdAt,
            Instant resolvedAt,
            Long version,
            List<String> unitKeys,
            Instant receivedAt,
            String receivedCondition,
            String inspectionNote,
            Long refundAmount,
            String refundReference,
            String refundStatus,
            String refundMethod,
            Long claimVersion,
            String claimedByProfileId,
            Instant claimedAt,
            Instant claimExpiresAt,
            UUID proofMediaId,
            String proofObjectKey,
            Instant completedAt) {
    }

    public record VerifyOrderLineReviewEligibilityResponse(
            boolean eligible,
            UUID orderLineId,
            UUID orderId,
            UUID productId,
            String fulfillmentStatus) {
    }
}
