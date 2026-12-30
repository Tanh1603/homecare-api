package com.homecare.commerce.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.NoArgsConstructor;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class CartDtos {

    public record AddCartItemRequest(
            @NotNull UUID productId,
            @Min(1) int quantity,
            UUID targetDeviceId,
            Long expectedVersion,
            Boolean replaceMerchant) {
    }

    public record UpdateCartItemRequest(
            @Min(0) int quantity,
            Long expectedVersion) {
    }

    public record SetCartInstallationRequest(
            @NotNull UUID offeringId,
            @NotNull UUID productId,
            Long expectedVersion) {
    }

    @Builder
    public record CartItemResponse(
            UUID id,
            UUID productId,
            String sku,
            String name,
            String brand,
            String category,
            String imageUrl,
            long unitPrice,
            int quantity,
            int availableQty,
            boolean active,
            boolean installable,
            String defaultInstallCategory,
            UUID targetDeviceId,
            long lineSubtotal,
            List<String> issues) {
    }

    @Builder
    public record CartResponse(
            UUID cartId,
            long version,
            UUID merchantId,
            String merchantName,
            List<CartItemResponse> items,
            UUID installationOfferingId,
            UUID installationProductId,
            long subtotal,
            int totalQuantity,
            List<String> validationIssues,
            Instant updatedAt) {
    }
}
