package com.homecare.commerce.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.homecare.commerce.client.ProviderOfferingClient;
import com.homecare.commerce.dto.CartDtos.AddCartItemRequest;
import com.homecare.commerce.dto.CartDtos.CartItemResponse;
import com.homecare.commerce.dto.CartDtos.CartResponse;
import com.homecare.commerce.dto.CartDtos.SetCartInstallationRequest;
import com.homecare.commerce.dto.CartDtos.UpdateCartItemRequest;
import com.homecare.commerce.entity.CartEntity;
import com.homecare.commerce.entity.CartItemEntity;
import com.homecare.commerce.entity.InventoryEntity;
import com.homecare.commerce.entity.MerchantEntity;
import com.homecare.commerce.entity.OrderLineEntity;
import com.homecare.commerce.entity.ProductEntity;
import com.homecare.commerce.exception.CommerceErrorCode;
import com.homecare.commerce.repository.CartItemRepository;
import com.homecare.commerce.repository.CartRepository;
import com.homecare.commerce.repository.InventoryRepository;
import com.homecare.commerce.repository.MerchantRepository;
import com.homecare.commerce.repository.ProductRepository;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.DomainException;
import com.homecare.provider.v1.VerifyOfferingResponse;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class CartDomainService {

    private final CartRepository cartRepository;
    private final CartItemRepository cartItemRepository;
    private final ProductRepository productRepository;
    private final InventoryRepository inventoryRepository;
    private final MerchantRepository merchantRepository;
    private final ProviderOfferingClient providerOfferingClient;

    @Transactional(readOnly = true)
    public CartResponse getCart(String customerId) {
        Optional<CartEntity> found = cartRepository.findByCustomerId(customerId);
        if (found.isEmpty()) {
            return emptyCartResponse();
        }
        return toCartResponse(found.get(), cartItemRepository.findByCartIdOrderByCreatedAtAscIdAsc(found.get().getId()));
    }

    @Transactional
    public CartResponse addItem(String customerId, AddCartItemRequest request) {
        ProductEntity product = productRepository.findById(request.productId())
                .orElseThrow(() -> new DomainException(CommerceErrorCode.PRODUCT_NOT_FOUND));
        if (!EntityStatus.ACTIVE.name().equalsIgnoreCase(product.getStatus())) {
            throw new DomainException(CommerceErrorCode.PRODUCT_NOT_FOUND);
        }
        int available = availableQty(product.getId());
        if (available <= 0) {
            throw new DomainException(CommerceErrorCode.STOCK_INSUFFICIENT);
        }

        Instant now = Instant.now();
        CartEntity cart = cartRepository.findByCustomerId(customerId).orElse(null);
        if (cart == null) {
            if (request.expectedVersion() != null && request.expectedVersion() != 0L) {
                throw new DomainException(CommerceErrorCode.CART_VERSION_CONFLICT);
            }
            cart = cartRepository.save(CartEntity.builder()
                    .id(UUID.randomUUID())
                    .customerId(customerId)
                    .merchantId(product.getMerchantId())
                    .version(0L)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
        } else {
            verifyVersion(cart, request.expectedVersion());
            if (cart.getMerchantId() != null && !cart.getMerchantId().equals(product.getMerchantId())) {
                if (!Boolean.TRUE.equals(request.replaceMerchant())) {
                    throw new DomainException(CommerceErrorCode.MIXED_MERCHANT_CART);
                }
                cartItemRepository.deleteByCartId(cart.getId());
                cart.setInstallationOfferingId(null);
                cart.setInstallationProductId(null);
                cart.setMerchantId(product.getMerchantId());
            } else if (cart.getMerchantId() == null) {
                cart.setMerchantId(product.getMerchantId());
            }
        }

        List<CartItemEntity> items = new ArrayList<>(cartItemRepository.findByCartIdOrderByCreatedAtAscIdAsc(cart.getId()));
        CartItemEntity existing = items.stream()
                .filter(i -> i.getProductId().equals(product.getId())
                        && Objects.equals(i.getTargetDeviceId(), request.targetDeviceId()))
                .findFirst()
                .orElse(null);

        if (existing != null) {
            int newQty = Math.addExact(existing.getQuantity(), request.quantity());
            if (newQty > available) {
                throw new DomainException(CommerceErrorCode.STOCK_INSUFFICIENT);
            }
            existing.setQuantity(newQty);
            existing.setUpdatedAt(now);
            cartItemRepository.save(existing);
        } else {
            if (request.quantity() > available) {
                throw new DomainException(CommerceErrorCode.STOCK_INSUFFICIENT);
            }
            CartItemEntity created = cartItemRepository.save(CartItemEntity.builder()
                    .id(UUID.randomUUID())
                    .cartId(cart.getId())
                    .productId(product.getId())
                    .quantity(request.quantity())
                    .targetDeviceId(request.targetDeviceId())
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
            items.add(created);
        }

        syncInstallationValidity(cart, items);
        cart.setUpdatedAt(now);
        cart = cartRepository.saveAndFlush(cart);
        return toCartResponse(cart, cartItemRepository.findByCartIdOrderByCreatedAtAscIdAsc(cart.getId()));
    }

    @Transactional
    public CartResponse updateItem(String customerId, UUID itemId, UpdateCartItemRequest request) {
        CartEntity cart = requireCart(customerId);
        verifyVersion(cart, request.expectedVersion());
        CartItemEntity item = cartItemRepository.findByIdAndCartId(itemId, cart.getId())
                .orElseThrow(() -> new DomainException(CommerceErrorCode.CART_ITEM_NOT_FOUND));

        Instant now = Instant.now();
        if (request.quantity() <= 0) {
            cartItemRepository.delete(item);
        } else {
            int available = availableQty(item.getProductId());
            if (request.quantity() > available) {
                throw new DomainException(CommerceErrorCode.STOCK_INSUFFICIENT);
            }
            item.setQuantity(request.quantity());
            item.setUpdatedAt(now);
            cartItemRepository.save(item);
        }

        List<CartItemEntity> remaining = cartItemRepository.findByCartIdOrderByCreatedAtAscIdAsc(cart.getId());
        if (remaining.isEmpty()) {
            cart.setMerchantId(null);
            cart.setInstallationOfferingId(null);
            cart.setInstallationProductId(null);
        } else {
            syncInstallationValidity(cart, remaining);
        }
        cart.setUpdatedAt(now);
        cart = cartRepository.saveAndFlush(cart);
        return toCartResponse(cart, remaining);
    }

    @Transactional
    public CartResponse removeItem(String customerId, UUID itemId, Long expectedVersion) {
        CartEntity cart = requireCart(customerId);
        verifyVersion(cart, expectedVersion);
        CartItemEntity item = cartItemRepository.findByIdAndCartId(itemId, cart.getId())
                .orElseThrow(() -> new DomainException(CommerceErrorCode.CART_ITEM_NOT_FOUND));

        cartItemRepository.delete(item);
        List<CartItemEntity> remaining = cartItemRepository.findByCartIdOrderByCreatedAtAscIdAsc(cart.getId());
        if (remaining.isEmpty()) {
            cart.setMerchantId(null);
            cart.setInstallationOfferingId(null);
            cart.setInstallationProductId(null);
        } else {
            syncInstallationValidity(cart, remaining);
        }
        cart.setUpdatedAt(Instant.now());
        cart = cartRepository.saveAndFlush(cart);
        return toCartResponse(cart, remaining);
    }

    @Transactional
    public CartResponse clearCart(String customerId, Long expectedVersion) {
        Optional<CartEntity> found = cartRepository.findByCustomerId(customerId);
        if (found.isEmpty()) {
            if (expectedVersion != null && expectedVersion != 0L) {
                throw new DomainException(CommerceErrorCode.CART_VERSION_CONFLICT);
            }
            return emptyCartResponse();
        }
        CartEntity cart = found.get();
        verifyVersion(cart, expectedVersion);
        cartItemRepository.deleteByCartId(cart.getId());
        cart.setMerchantId(null);
        cart.setInstallationOfferingId(null);
        cart.setInstallationProductId(null);
        cart.setUpdatedAt(Instant.now());
        cart = cartRepository.saveAndFlush(cart);
        return toCartResponse(cart, List.of());
    }

    @Transactional
    public CartResponse setInstallation(String customerId, SetCartInstallationRequest request) {
        CartEntity cart = requireCart(customerId);
        verifyVersion(cart, request.expectedVersion());
        List<CartItemEntity> items = cartItemRepository.findByCartIdOrderByCreatedAtAscIdAsc(cart.getId());
        if (!isInstallationSelectionValid(items, request.productId())) {
            throw new DomainException(CommerceErrorCode.CART_INSTALLATION_INVALID);
        }
        ProductEntity product = productRepository.findById(request.productId())
                .orElseThrow(() -> new DomainException(CommerceErrorCode.CART_INSTALLATION_INVALID));
        String requiredCategory = product.getDefaultInstallCategory();
        if (requiredCategory == null || requiredCategory.isBlank()) {
            throw new DomainException(CommerceErrorCode.CART_INSTALLATION_INVALID,
                    "Product is missing default installation category configuration.");
        }
        VerifyOfferingResponse offering = providerOfferingClient.verify(request.offeringId());
        if (!offering.getActive()) {
            throw new DomainException(CommerceErrorCode.CART_INSTALLATION_INVALID,
                    "Selected installation service is unavailable.");
        }
        UUID installProviderId;
        try {
            installProviderId = UUID.fromString(offering.getProviderId());
        } catch (IllegalArgumentException ex) {
            throw new DomainException(CommerceErrorCode.CART_INSTALLATION_INVALID,
                    "Selected installation provider is invalid.");
        }
        if (!providerOfferingClient.isInstallProviderAffiliated(product.getMerchantId(), installProviderId)) {
            throw new DomainException(CommerceErrorCode.CART_INSTALLATION_INVALID,
                    "Selected installation provider is neither the merchant nor an affiliated service partner.");
        }
        String offeringCategory = offering.getCategory();
        if (offeringCategory == null || offeringCategory.isBlank()
                || !requiredCategory.trim().equalsIgnoreCase(offeringCategory.trim())) {
            throw new DomainException(CommerceErrorCode.CART_INSTALLATION_INVALID,
                    "Selected installation service category does not match product installation category.");
        }
        cart.setInstallationOfferingId(request.offeringId());
        cart.setInstallationProductId(request.productId());
        cart.setUpdatedAt(Instant.now());
        cart = cartRepository.saveAndFlush(cart);
        return toCartResponse(cart, items);
    }

    @Transactional
    public CartResponse clearInstallation(String customerId, Long expectedVersion) {
        Optional<CartEntity> found = cartRepository.findByCustomerId(customerId);
        if (found.isEmpty()) {
            return emptyCartResponse();
        }
        CartEntity cart = found.get();
        verifyVersion(cart, expectedVersion);
        cart.setInstallationOfferingId(null);
        cart.setInstallationProductId(null);
        cart.setUpdatedAt(Instant.now());
        cart = cartRepository.saveAndFlush(cart);
        return toCartResponse(cart, cartItemRepository.findByCartIdOrderByCreatedAtAscIdAsc(cart.getId()));
    }

    /**
     * Removes only purchased quantities from the customer's server cart after order creation.
     * Preserves items added concurrently from another device and stays a no-op for older clients
     * that do not maintain a server cart.
     */
    @Transactional
    public void reconcileAfterOrder(String customerId, List<OrderLineEntity> purchasedLines, UUID installOfferingId) {
        Optional<CartEntity> found = cartRepository.findByCustomerId(customerId);
        if (found.isEmpty()) {
            return;
        }
        CartEntity cart = found.get();
        List<CartItemEntity> items = new ArrayList<>(cartItemRepository.findByCartIdOrderByCreatedAtAscIdAsc(cart.getId()));
        if (items.isEmpty()) {
            return;
        }

        boolean changed = false;
        Instant now = Instant.now();
        for (OrderLineEntity line : purchasedLines) {
            int remainingToSubtract = line.getQuantity();
            for (int i = 0; i < items.size() && remainingToSubtract > 0; i++) {
                CartItemEntity item = items.get(i);
                if (!item.getProductId().equals(line.getProductId())) {
                    continue;
                }
                if (line.getTargetDeviceId() != null && !Objects.equals(item.getTargetDeviceId(), line.getTargetDeviceId())) {
                    continue;
                }
                if (line.getTargetDeviceId() == null && item.getTargetDeviceId() != null) {
                    continue;
                }
                int deduct = Math.min(item.getQuantity(), remainingToSubtract);
                int newQty = item.getQuantity() - deduct;
                remainingToSubtract -= deduct;
                changed = true;
                if (newQty <= 0) {
                    cartItemRepository.delete(item);
                    items.remove(i);
                    i--;
                } else {
                    item.setQuantity(newQty);
                    item.setUpdatedAt(now);
                    cartItemRepository.save(item);
                }
            }
        }

        if (installOfferingId != null && Objects.equals(cart.getInstallationOfferingId(), installOfferingId)) {
            cart.setInstallationOfferingId(null);
            cart.setInstallationProductId(null);
            changed = true;
        }

        if (changed) {
            if (items.isEmpty()) {
                cart.setMerchantId(null);
                cart.setInstallationOfferingId(null);
                cart.setInstallationProductId(null);
            } else {
                syncInstallationValidity(cart, items);
            }
            cart.setUpdatedAt(now);
            cartRepository.save(cart);
        }
    }

    private CartEntity requireCart(String customerId) {
        return cartRepository.findByCustomerId(customerId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.CART_ITEM_NOT_FOUND));
    }

    private static void verifyVersion(CartEntity cart, Long expectedVersion) {
        if (expectedVersion != null && !Objects.equals(cart.getVersion(), expectedVersion)) {
            throw new DomainException(CommerceErrorCode.CART_VERSION_CONFLICT);
        }
    }

    private int availableQty(UUID productId) {
        return inventoryRepository.findByProductId(productId)
                .map(InventoryEntity::getAvailableQty)
                .orElse(0);
    }

    private void syncInstallationValidity(CartEntity cart, List<CartItemEntity> items) {
        if (cart.getInstallationOfferingId() == null) {
            return;
        }
        if (!isInstallationSelectionValid(items, cart.getInstallationProductId())) {
            cart.setInstallationOfferingId(null);
            cart.setInstallationProductId(null);
        }
    }

    private boolean isInstallationSelectionValid(List<CartItemEntity> items, UUID targetProductId) {
        if (items.isEmpty()) {
            return false;
        }
        Map<UUID, ProductEntity> products = productRepository.findAllById(
                        items.stream().map(CartItemEntity::getProductId).distinct().toList())
                .stream()
                .collect(Collectors.toMap(ProductEntity::getId, Function.identity()));
        int totalInstallableQty = 0;
        boolean targetValid = false;
        for (CartItemEntity item : items) {
            ProductEntity product = products.get(item.getProductId());
            if (product != null && product.isInstallable()) {
                totalInstallableQty += item.getQuantity();
                if (targetProductId == null || product.getId().equals(targetProductId)) {
                    targetValid = true;
                }
            }
        }
        return totalInstallableQty == 1 && targetValid;
    }

    private CartResponse emptyCartResponse() {
        return CartResponse.builder()
                .cartId(null)
                .version(0L)
                .merchantId(null)
                .merchantName(null)
                .items(List.of())
                .installationOfferingId(null)
                .installationProductId(null)
                .subtotal(0L)
                .totalQuantity(0)
                .validationIssues(List.of())
                .updatedAt(null)
                .build();
    }

    private CartResponse toCartResponse(CartEntity cart, List<CartItemEntity> items) {
        if (items.isEmpty()) {
            return CartResponse.builder()
                    .cartId(cart.getId())
                    .version(cart.getVersion() != null ? cart.getVersion() : 0L)
                    .merchantId(cart.getMerchantId())
                    .merchantName(null)
                    .items(List.of())
                    .installationOfferingId(null)
                    .installationProductId(null)
                    .subtotal(0L)
                    .totalQuantity(0)
                    .validationIssues(List.of())
                    .updatedAt(cart.getUpdatedAt())
                    .build();
        }

        List<UUID> productIds = items.stream().map(CartItemEntity::getProductId).distinct().toList();
        Map<UUID, ProductEntity> productsById = productRepository.findAllById(productIds).stream()
                .collect(Collectors.toMap(ProductEntity::getId, Function.identity()));
        Map<UUID, Integer> stockByProduct = inventoryRepository.findByProductIdIn(productIds).stream()
                .collect(Collectors.toMap(InventoryEntity::getProductId, InventoryEntity::getAvailableQty, (a, b) -> a));

        String merchantName = null;
        if (cart.getMerchantId() != null) {
            merchantName = merchantRepository.findById(cart.getMerchantId())
                    .map(MerchantEntity::getName)
                    .orElse(null);
        }

        List<CartItemResponse> itemResponses = new ArrayList<>(items.size());
        List<String> cartIssues = new ArrayList<>();
        long subtotal = 0L;
        int totalQty = 0;

        for (CartItemEntity item : items) {
            ProductEntity product = productsById.get(item.getProductId());
            int available = stockByProduct.getOrDefault(item.getProductId(), 0);
            boolean active = product != null && EntityStatus.ACTIVE.name().equalsIgnoreCase(product.getStatus());
            long unitPrice = product != null ? product.getUnitPrice() : 0L;
            List<String> issues = new ArrayList<>();
            if (product == null || !active) {
                issues.add("PRODUCT_UNAVAILABLE");
            } else if (available <= 0) {
                issues.add("OUT_OF_STOCK");
            } else if (item.getQuantity() > available) {
                issues.add("INSUFFICIENT_STOCK");
            }
            if (!issues.isEmpty()) {
                cartIssues.addAll(issues);
            }
            long lineSubtotal = unitPrice * item.getQuantity();
            subtotal += lineSubtotal;
            totalQty += item.getQuantity();

            itemResponses.add(CartItemResponse.builder()
                    .id(item.getId())
                    .productId(item.getProductId())
                    .sku(product != null ? product.getSku() : null)
                    .name(product != null ? product.getName() : "Sản phẩm không khả dụng")
                    .brand(product != null ? product.getBrand() : null)
                    .category(product != null ? product.getCategory() : null)
                    .imageUrl(product != null ? product.getImageUrl() : null)
                    .unitPrice(unitPrice)
                    .quantity(item.getQuantity())
                    .availableQty(available)
                    .active(active)
                    .installable(product != null && product.isInstallable())
                    .defaultInstallCategory(product != null ? product.getDefaultInstallCategory() : null)
                    .targetDeviceId(item.getTargetDeviceId())
                    .lineSubtotal(lineSubtotal)
                    .issues(issues)
                    .build());
        }

        return CartResponse.builder()
                .cartId(cart.getId())
                .version(cart.getVersion() != null ? cart.getVersion() : 0L)
                .merchantId(cart.getMerchantId())
                .merchantName(merchantName)
                .items(itemResponses)
                .installationOfferingId(cart.getInstallationOfferingId())
                .installationProductId(cart.getInstallationProductId())
                .subtotal(subtotal)
                .totalQuantity(totalQty)
                .validationIssues(cartIssues.stream().distinct().toList())
                .updatedAt(cart.getUpdatedAt())
                .build();
    }
}
