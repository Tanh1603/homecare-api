package com.homecare.commerce.service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.homecare.commerce.client.HouseholdAddressClient;
import com.homecare.commerce.client.ProviderOfferingClient;
import com.homecare.commerce.config.CommerceAppProperties;
import com.homecare.commerce.dto.CommerceDtos.CommerceCapabilitiesResponse;
import com.homecare.commerce.dto.CommerceDtos.ConfirmManualRefundRequest;
import com.homecare.commerce.dto.CommerceDtos.CreateOrderRequest;
import com.homecare.commerce.dto.CommerceDtos.CreateOrderReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.DeliverCodOrderRequest;
import com.homecare.commerce.dto.CommerceDtos.DeliveryFailedReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.FulfillOrderLineRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderLineRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderLineResponse;
import com.homecare.commerce.dto.CommerceDtos.OrderResponse;
import com.homecare.commerce.dto.CommerceDtos.OrderReturnResponse;
import com.homecare.commerce.dto.CommerceDtos.PaymentAttemptResponse;
import com.homecare.commerce.dto.CommerceDtos.ProductInput;
import com.homecare.commerce.dto.CommerceDtos.ProductResponse;
import com.homecare.commerce.dto.CommerceDtos.ReceiveOrderReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.ResolveOrderReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.ShippingAddressSnapshotResponse;
import com.homecare.commerce.dto.CommerceDtos.TakeoverManualRefundRequest;
import com.homecare.commerce.dto.CommerceDtos.UpdateInstallationConsentRequest;
import com.homecare.commerce.dto.CommerceDtos.VerifyOrderLineReviewEligibilityResponse;
import com.homecare.commerce.entity.CommerceOutboxEventEntity;
import com.homecare.commerce.entity.DeviceEligibility;
import com.homecare.commerce.entity.InstallationRefundEntity;
import com.homecare.commerce.entity.InventoryEntity;
import com.homecare.commerce.entity.InventoryReservationEntity;
import com.homecare.commerce.entity.MerchantEntity;
import com.homecare.commerce.entity.OrderComponentSnapshotEntity;
import com.homecare.commerce.entity.OrderEntity;
import com.homecare.commerce.entity.OrderLineEntity;
import com.homecare.commerce.entity.OrderReturnRequestEntity;
import com.homecare.commerce.entity.OrderStatus;
import com.homecare.commerce.entity.PartsClaimOperationEntity;
import com.homecare.commerce.entity.PaymentAttemptEntity;
import com.homecare.commerce.entity.PaymentAttemptStatus;
import com.homecare.commerce.entity.PaymentMethod;
import com.homecare.commerce.entity.ProductEntity;
import com.homecare.commerce.entity.ProductType;
import com.homecare.commerce.entity.RefundOperationEntity;
import com.homecare.commerce.entity.WarrantyStartTrigger;
import com.homecare.commerce.exception.CommerceErrorCode;
import com.homecare.commerce.repository.CommerceOutboxEventRepository;
import com.homecare.commerce.repository.InstallationRefundRepository;
import com.homecare.commerce.repository.InventoryRepository;
import com.homecare.commerce.repository.InventoryReservationRepository;
import com.homecare.commerce.repository.MerchantRepository;
import com.homecare.commerce.repository.OrderComponentSnapshotRepository;
import com.homecare.commerce.repository.OrderLineRepository;
import com.homecare.commerce.repository.OrderRepository;
import com.homecare.commerce.repository.OrderReturnRequestRepository;
import com.homecare.commerce.repository.PartsClaimOperationRepository;
import com.homecare.commerce.repository.PaymentAttemptRepository;
import com.homecare.commerce.repository.ProductRepository;
import com.homecare.commerce.repository.RefundOperationRepository;
import com.homecare.commerce.security.CommerceAccessPolicy;
import com.homecare.commerce.security.OrderReadScope;
import com.homecare.commerce.security.OrderSpecifications;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.EtagSupport;
import com.homecare.common.web.PageResponse;
import com.homecare.provider.v1.VerifyOfferingResponse;

import lombok.Builder;
import lombok.RequiredArgsConstructor;
import com.homecare.common.idempotency.IdempotencyService;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.ObjectMapper;
import com.homecare.commerce.client.CommerceMediaAdapter;
import com.homecare.commerce.entity.PartCompatibilityEntity;

@Service
@RequiredArgsConstructor
public class CommerceDomainService {

    public static final String EXCHANGE = DomainEventContracts.EXCHANGE;

    private final MerchantRepository merchantRepository;
    private final ProductRepository productRepository;
    private final InventoryRepository inventoryRepository;
    private final InventoryReservationRepository reservationRepository;
    private final OrderRepository orderRepository;
    private final OrderLineRepository orderLineRepository;
    private final OrderComponentSnapshotRepository componentSnapshotRepository;
    private final OrderReturnRequestRepository returnRequestRepository;
    private final PaymentAttemptRepository paymentAttemptRepository;
    private final RefundOperationRepository refundOperationRepository;
    private final CommerceOutboxEventRepository outboxEventRepository;
    private final VnpaySandboxStrategy vnpayStrategy;
    private final ObjectMapper objectMapper;
    private final ProviderOfferingClient providerOfferingClient;
    private final HouseholdAddressClient householdAddressClient;
    private final PlatformTransactionManager transactionManager;
    private final CommerceAccessPolicy accessPolicy;
    private final CommerceAppProperties appProperties;
    private final PartCompatibilityService partCompatibilityService;
    private final CommerceMediaAdapter commerceMediaAdapter;
    private final InstallationRefundRepository installationRefundRepository;
    private final PartsClaimOperationRepository partsClaimOperationRepository;
    private final CartDomainService cartDomainService;

    private Pageable pageRequest(int page, int size, String sort, boolean products) {
        PageResponse.validate(page, size);
        String[] parts = (sort == null ? "createdAt,desc" : sort).split(",");
        var allowed = products ? Set.of("createdAt", "name", "unitPrice", "id")
                : Set.of("createdAt", "totalAmount", "id");
        if (parts.length > 2 || !allowed.contains(parts[0]))
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        String direction = parts.length == 2 ? parts[1] : "asc";
        if (!Set.of("asc", "desc").contains(direction))
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        var order = Sort.by(Direction.fromString(direction), parts[0]);
        return PageRequest.of(page - 1, size, order.and(Sort.by("id")));
    }

    @Transactional(readOnly = true)
    public PageResponse<ProductResponse> productsPage(String category, String q, UUID merchantId,
            Long minPrice, Long maxPrice, Boolean inStock, String sort, int page, int size) {
        return productsPage(category, q, merchantId, minPrice, maxPrice, inStock, sort, false, page, size);
    }

    @Transactional(readOnly = true)
    public PageResponse<ProductResponse> productsPage(String category, String q, UUID merchantId,
            Long minPrice, Long maxPrice, Boolean inStock, String sort, boolean includeInactive, int page, int size) {
        if ((minPrice != null && minPrice < 0) || (maxPrice != null && maxPrice < 0)
                || (minPrice != null && maxPrice != null && minPrice > maxPrice))
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        Pageable pageable = pageRequest(page, size, sort, true);
        var result = includeInactive
                ? productRepository.searchIncludingInactive(category, q, merchantId, minPrice, maxPrice, inStock,
                        pageable)
                : productRepository.search(category, q, merchantId, minPrice, maxPrice, inStock, pageable);
        List<ProductEntity> content = result.getContent();
        if (content.isEmpty()) {
            return PageResponse.of(List.of(), page, size, result.getTotalElements());
        }
        var merchantNames = merchantRepository
                .findAllById(content.stream().map(ProductEntity::getMerchantId).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(MerchantEntity::getId, MerchantEntity::getName));
        var invByProduct = inventoryRepository.findByProductIdIn(content.stream().map(ProductEntity::getId).toList())
                .stream().collect(Collectors.toMap(InventoryEntity::getProductId, i -> i));
        var items = content.stream()
                .map(p -> toProductResponse(p, merchantNames.getOrDefault(p.getMerchantId(), "HomeCare Mall"),
                        invByProduct.get(p.getId())))
                .toList();
        return PageResponse.of(items, page, size, result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public PageResponse<OrderResponse> ordersPage(
            ActorContext actor, String status, String q, String sort, int page, int size) {
        MerchantEntity merchant = actor.mode() == AccessMode.ORGANIZATION
                ? merchantRepository.findByOrganizationId(actor.organizationId())
                        .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN))
                : null;
        OrderReadScope scope = accessPolicy.orderReadScope(actor, merchant);
        var result = orderRepository.findAll(
                OrderSpecifications.withScope(scope, status, q),
                pageRequest(page, size, sort, false));
        List<OrderEntity> content = result.getContent();
        if (content.isEmpty()) {
            return PageResponse.of(List.of(), page, size, result.getTotalElements());
        }
        List<UUID> orderIds = content.stream().map(OrderEntity::getId).toList();
        var linesByOrder = orderLineRepository.findByOrderIdIn(orderIds).stream()
                .collect(Collectors.groupingBy(OrderLineEntity::getOrderId));
        var attemptsByOrder = paymentAttemptRepository.findByOrderIdInOrderByCreatedAtDesc(orderIds).stream()
                .collect(Collectors.groupingBy(PaymentAttemptEntity::getOrderId));
        var installationIds = content.stream().filter(o -> o.getInstallOfferingId() != null)
                .map(OrderEntity::getId).toList();
        Map<UUID, OrderComponentSnapshotEntity> installations = installationIds.isEmpty() ? Map.of()
                : componentSnapshotRepository.findByOrderIdInAndComponentType(installationIds, "INSTALLATION").stream()
                        .collect(Collectors.toMap(OrderComponentSnapshotEntity::getOrderId, s -> s, (first, other) -> first));
        var items = content.stream()
                .map(o -> toOrderResponse(o, installations.get(o.getId()),
                        linesByOrder.getOrDefault(o.getId(), List.of()),
                        attemptsByOrder.getOrDefault(o.getId(), List.of())))
                .toList();
        return PageResponse.of(items, page, size, result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrderForPortal(ActorContext actor, UUID id) {
        var order = orderRepository.findById(id)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(order.getMerchantId()).orElse(null);
        if (!accessPolicy.isOrderVisible(actor, order, merchant)) {
            throw new DomainException(CommerceErrorCode.ORDER_NOT_FOUND);
        }
        return toOrderResponse(order);
    }

    @Transactional
    public ProductResponse saveProduct(UUID id, ProductInput input, ActorContext actor) {
        var item = id == null ? new ProductEntity()
                : productRepository.findById(id)
                        .orElseThrow(() -> new DomainException(CommerceErrorCode.PRODUCT_NOT_FOUND));
        UUID merchantId = id == null ? input.merchantId() : item.getMerchantId();
        if (merchantId == null)
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        MerchantEntity merchant = merchantRepository.findById(merchantId)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND));
        accessPolicy.assertCanManageCatalog(actor, merchant);
        return saveProductInternal(id, item, merchant, input, actor);
    }

    private ProductResponse saveProductInternal(
            UUID id, ProductEntity item, MerchantEntity merchantEntity, ProductInput input, ActorContext actor) {
        UUID merchant = merchantEntity.getId();
        if (input.merchantId() != null && !merchant.equals(input.merchantId()))
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        if (id == null) {
            if (input.sku() == null || input.name() == null || input.category() == null || input.brand() == null
                    || input.unitPrice() == null)
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
            item.setId(UUID.randomUUID());
            item.setMerchantId(merchant);
            item.setStatus(EntityStatus.ACTIVE.name());
            item.setProductType(ProductType.SMALL_PART.name());
            item.setReturnWindowDays(7);
            item.setModel(null);
            item.setDeviceEligibility(DeviceEligibility.NONE);
            item.setWarrantyStartTrigger(WarrantyStartTrigger.DELIVERY_DATE);
        }
        if (input.sku() != null)
            item.setSku(input.sku());
        if (input.name() != null)
            item.setName(input.name());
        if (input.category() != null)
            item.setCategory(input.category());
        if (input.brand() != null)
            item.setBrand(input.brand());
        if (input.productType() != null)
            item.setProductType(input.productType().name());
        if (input.warrantyMonths() != null)
            item.setWarrantyMonths(input.warrantyMonths());
        if (input.returnWindowDays() != null)
            item.setReturnWindowDays(input.returnWindowDays());
        if (input.description() != null)
            item.setDescription(input.description());
        if (input.imageUrl() != null)
            item.setImageUrl(input.imageUrl());
        if (input.unitPrice() != null)
            item.setUnitPrice(input.unitPrice());
        if (input.status() != null)
            item.setStatus(input.status());
        if (input.model() != null)
            item.setModel(normalizeOptionalModel(input.model()));
        if (input.deviceEligibility() != null) {
            item.setDeviceEligibility(input.deviceEligibility());
        } else if (item.getDeviceEligibility() == null) {
            item.setDeviceEligibility(DeviceEligibility.NONE);
        }
        if (input.warrantyStartTrigger() == WarrantyStartTrigger.CUSTOMER_ACTIVATION
                && (id == null || item.getWarrantyStartTrigger() != WarrantyStartTrigger.CUSTOMER_ACTIVATION)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "CUSTOMER_ACTIVATION warranty start trigger is not supported for new configurations in v0.2.");
        }
        if (input.warrantyStartTrigger() != null) {
            item.setWarrantyStartTrigger(input.warrantyStartTrigger());
        } else if (item.getWarrantyStartTrigger() == null) {
            item.setWarrantyStartTrigger(WarrantyStartTrigger.DELIVERY_DATE);
        }
        if (input.installable() != null) {
            item.setInstallable(input.installable());
        }
        if (input.defaultInstallCategory() != null) {
            item.setDefaultInstallCategory(input.defaultInstallCategory().trim());
        }
        if (input.imageMediaId() != null) {
            commerceMediaAdapter.attachOrReplaceProductImage(actor, merchantEntity, item, input.imageMediaId(),
                    Instant.now());
        }
        productRepository.saveAndFlush(item);
        if (id == null)
            inventoryRepository.save(InventoryEntity.builder().id(UUID.randomUUID()).productId(item.getId()).build());
        return toProductResponse(item);
    }

    @Transactional
    public void deleteProduct(UUID id, ActorContext actor) {
        var item = productRepository.findById(id)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.PRODUCT_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(item.getMerchantId())
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND));
        accessPolicy.assertCanManageCatalog(actor, merchant);
        item.setStatus(EntityStatus.INACTIVE.name());
        productRepository.save(item);
    }

    @Transactional
    public ProductResponse updateInventory(UUID id, int quantity, ActorContext actor) {
        if (quantity < 0)
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        var item = productRepository.findById(id)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.PRODUCT_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(item.getMerchantId())
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND));
        accessPolicy.assertCanManageCatalog(actor, merchant);
        var inventory = inventoryRepository.lockByProductId(id)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND));
        inventory.setAvailableQty(quantity);
        inventoryRepository.save(inventory);
        return toProductResponse(item);
    }

    public CommerceCapabilitiesResponse getCapabilities() {
        return new CommerceCapabilitiesResponse(
                appProperties.getCommerce().isCodEnabled(),
                appProperties.getCommerce().isManualRefundClaimEnabled());
    }

    @Transactional
    public OrderResponse cancelOrder(UUID id, ActorContext actor) {
        var order = orderRepository.lockById(id)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(order.getMerchantId()).orElse(null);
        accessPolicy.assertCanCancelOrder(actor, order, merchant);
        return cancelOrderInternal(order);
    }

    private OrderResponse cancelOrderInternal(OrderEntity order) {
        if (OrderStatus.CANCELLED.name().equals(order.getStatus()))
            return toOrderResponse(order);
        PaymentMethod method = PaymentMethod.fromNullable(order.getPaymentMethod());
        boolean cancellableVnpay = method == PaymentMethod.VNPAY
                && OrderStatus.AWAITING_PAYMENT.name().equals(order.getStatus());
        boolean cancellableCod = method == PaymentMethod.COD
                && OrderStatus.CONFIRMED.name().equals(order.getStatus())
                && "UNPAID".equals(order.getPaymentStatus())
                && order.getDispatchedAt() == null;
        if (!cancellableVnpay && !cancellableCod)
            throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE);
        releaseReservations(order, true);
        order.setStatus(OrderStatus.CANCELLED.name());
        order.setUpdatedAt(Instant.now());
        orderRepository.save(order);
        publishDomainEvent(DomainEventContracts.ORDER_CANCELLED, order);
        return toOrderResponse(order);
    }

    @Transactional
    public OrderResponse dispatchCodOrder(ActorContext actor, UUID orderId) {
        OrderEntity order = orderRepository.lockById(orderId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(order.getMerchantId()).orElse(null);
        accessPolicy.assertCanFulfillOrder(actor, merchant);
        if (PaymentMethod.fromNullable(order.getPaymentMethod()) != PaymentMethod.COD) {
            throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE, "Only COD orders can be dispatched via this endpoint.");
        }
        if (!OrderStatus.CONFIRMED.name().equals(order.getStatus()) || !"UNPAID".equals(order.getPaymentStatus())) {
            throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE, "COD order must be CONFIRMED and UNPAID to dispatch.");
        }
        if (order.getDispatchedAt() != null) {
            return toOrderResponse(order);
        }
        Instant now = Instant.now();
        order.setDispatchedAt(now);
        order.setUpdatedAt(now);
        orderRepository.save(order);
        return toOrderResponse(order);
    }

    @Transactional
    public OrderResponse recordCodDeliveryFailedReturn(ActorContext actor, UUID orderId, DeliveryFailedReturnRequest request) {
        OrderEntity order = orderRepository.lockById(orderId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(order.getMerchantId()).orElse(null);
        accessPolicy.assertCanFulfillOrder(actor, merchant);
        if (PaymentMethod.fromNullable(order.getPaymentMethod()) != PaymentMethod.COD) {
            throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE, "Only COD orders support delivery-failed return.");
        }
        if (OrderStatus.CANCELLED.name().equals(order.getStatus()) && order.getDeliveryFailedAt() != null) {
            return toOrderResponse(order);
        }
        if (!OrderStatus.CONFIRMED.name().equals(order.getStatus())
                || !"UNPAID".equals(order.getPaymentStatus())
                || order.getDispatchedAt() == null) {
            throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE,
                    "COD order must be dispatched (CONFIRMED + UNPAID) before recording delivery failure.");
        }
        String condition = request.condition().trim().toUpperCase();
        if (!"RESELLABLE".equals(condition) && !"DAMAGED".equals(condition)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "condition must be RESELLABLE or DAMAGED.");
        }
        Instant now = Instant.now();
        releaseReservations(order, "RESELLABLE".equals(condition));
        order.setStatus(OrderStatus.CANCELLED.name());
        order.setDeliveryFailureCondition(condition);
        order.setDeliveryFailureReason(request.reason().trim());
        order.setDeliveryFailedAt(now);
        order.setUpdatedAt(now);
        orderRepository.save(order);
        publishDomainEvent(DomainEventContracts.ORDER_CANCELLED, order);
        return toOrderResponse(order);
    }

    @Transactional
    public void expireOrder(UUID id, Instant now) {
        var order = orderRepository.lockById(id).orElse(null);
        if (order == null
                || PaymentMethod.fromNullable(order.getPaymentMethod()) != PaymentMethod.VNPAY
                || !OrderStatus.AWAITING_PAYMENT.name().equals(order.getStatus())
                || order.getQuoteExpiresAt().isAfter(now))
            return;
        releaseReservations(order, true);
        order.setStatus(OrderStatus.CANCELLED.name());
        order.setUpdatedAt(now);
        orderRepository.save(order);
        publishDomainEvent(DomainEventContracts.ORDER_CANCELLED, order);
    }

    private void releaseReservations(OrderEntity order, boolean restockAvailable) {
        List<InventoryReservationEntity> reservations = reservationRepository.findByOrderId(order.getId())
                .stream()
                .sorted(Comparator.comparing(InventoryReservationEntity::getProductId))
                .toList();
        for (var reservation : reservations) {
            if (!EntityStatus.ACTIVE.name().equals(reservation.getStatus()))
                continue;
            var inventory = inventoryRepository.lockByProductId(reservation.getProductId()).orElseThrow();
            if (restockAvailable) {
                inventory.setAvailableQty(Math.addExact(inventory.getAvailableQty(), reservation.getQuantity()));
            }
            inventory.setReservedQty(inventory.getReservedQty() - reservation.getQuantity());
            inventoryRepository.save(inventory);
            reservation.setStatus("RELEASED");
            reservation.setResolvedAt(Instant.now());
            reservationRepository.save(reservation);
        }
    }

    @Transactional(readOnly = true)
    public ProductResponse getProduct(UUID productId) {
        ProductEntity p = productRepository.findById(productId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.PRODUCT_NOT_FOUND));
        return toProductResponse(p);
    }

    @Transactional
    public OrderResponse createOrder(String buyerProfileId, CreateOrderRequest request) {
        return createOrder(buyerProfileId, null, request);
    }

    public OrderResponse createOrder(String buyerProfileId, String buyerName, CreateOrderRequest request) {
        return createOrder(buyerProfileId, buyerName, request, null);
    }

    private static void verifyReplay(String stored, String fingerprint) {
        if (!fingerprint.equals(stored)) {
            throw new IdempotencyService.IdempotencyException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different request payload.");
        }
    }

    private record LegacyVnpayCreateOrderFingerprint(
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
    }

    private String computeCreateOrderFingerprint(CreateOrderRequest request, PaymentMethod method) {
        if (method == PaymentMethod.VNPAY) {
            LegacyVnpayCreateOrderFingerprint legacy = new LegacyVnpayCreateOrderFingerprint(
                    request.items(),
                    request.shippingAddress(),
                    request.shippingAddressId(),
                    request.installOfferingId(),
                    request.serviceAddressId(),
                    request.preferredInstallStart(),
                    request.installProviderId(),
                    request.installConsentAccepted(),
                    request.installConsentVersion(),
                    request.bookingId());
            return IdempotencyService.sha256Hex(objectMapper.writeValueAsString(legacy));
        }
        CreateOrderRequest normalized = new CreateOrderRequest(
                request.items(),
                request.shippingAddress(),
                request.shippingAddressId(),
                request.installOfferingId(),
                request.serviceAddressId(),
                request.preferredInstallStart(),
                request.installProviderId(),
                request.installConsentAccepted(),
                request.installConsentVersion(),
                request.bookingId(),
                method.name());
        return IdempotencyService.sha256Hex(objectMapper.writeValueAsString(normalized));
    }

    private OrderResponse replayOrder(String buyer, String key, String fingerprint, PaymentMethod requestedMethod) {
        return orderRepository.findByBuyerProfileIdAndIdempotencyKey(buyer, key).map(order -> {
            verifyReplay(order.getRequestFingerprint(), fingerprint);
            if (PaymentMethod.fromNullable(order.getPaymentMethod()) != requestedMethod) {
                throw new IdempotencyService.IdempotencyException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                        "Idempotency-Key was already used with a different paymentMethod.");
            }
            return toOrderResponse(order);
        }).orElse(null);
    }

    public OrderResponse createOrder(String buyerProfileId, String buyerName, CreateOrderRequest request, String key) {
        PaymentMethod paymentMethod = PaymentMethod.fromNullable(request.paymentMethod());
        String fingerprint = key == null ? null : computeCreateOrderFingerprint(request, paymentMethod);
        if (key != null) {
            OrderResponse replay = replayOrder(buyerProfileId, key, fingerprint, paymentMethod);
            if (replay != null) return replay;
        }
        if (paymentMethod == PaymentMethod.COD) {
            if (!appProperties.getCommerce().isCodEnabled()) {
                throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE,
                        "COD checkout is currently disabled.");
            }
            if (request.installOfferingId() != null || request.serviceAddressId() != null || request.bookingId() != null) {
                throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE,
                        "COD is not supported for orders with installation or linked service bookings.");
            }
        }
        if (request.installOfferingId() != null && request.serviceAddressId() == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "serviceAddressId is required when installation is selected.");
        }
        if (request.serviceAddressId() != null && request.installOfferingId() == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "installOfferingId is required when serviceAddressId is provided.");
        }
        if (request.shippingAddressId() == null
                && (request.shippingAddress() == null || request.shippingAddress().isBlank())) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Either shippingAddressId or shippingAddress is required.");
        }
        HouseholdAddressClient.ResolvedShippingAddress resolvedAddress = request.shippingAddressId() != null
                ? householdAddressClient.resolveUserAddress(request.shippingAddressId(), buyerProfileId)
                : null;
        HouseholdAddressClient.ResolvedShippingAddress resolvedServiceAddress = request.serviceAddressId() != null
                ? householdAddressClient.resolveUserAddress(request.serviceAddressId(), buyerProfileId)
                : null;
        VerifyOfferingResponse installationOffering = request.installOfferingId() != null
                ? providerOfferingClient.verify(request.installOfferingId())
                : null;
        if (installationOffering != null && !installationOffering.getActive()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Installation is not available for the selected offering.");
        }
        UUID resolvedInstallProviderId = null;
        if (installationOffering != null) {
            if (!Boolean.TRUE.equals(request.installConsentAccepted())) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Buyer consent to installation provider and price is required before checkout.");
            }
            if (installationOffering.getProviderId() == null || installationOffering.getProviderId().isBlank()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Selected installation offering has no valid provider.");
            }
            resolvedInstallProviderId = UUID.fromString(installationOffering.getProviderId());
            if (request.installProviderId() != null && !request.installProviderId().equals(resolvedInstallProviderId)) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Selected installation provider does not match offering provider.");
            }
        }
        String canonicalShippingAddress = resolvedAddress != null
                ? resolvedAddress.formattedAddress()
                : request.shippingAddress().trim();

        final UUID finalInstallProviderId = resolvedInstallProviderId;
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        try {
            return tx.execute(status -> createOrderInTx(
                    buyerProfileId, buyerName, request, resolvedAddress, resolvedServiceAddress,
                    installationOffering, finalInstallProviderId, canonicalShippingAddress, key, fingerprint, paymentMethod));
        } catch (RuntimeException failure) {
            // A competing checkout may win the unique key or reserve the last unit. Read after rollback.
            if (key != null) {
                OrderResponse winner = replayOrder(buyerProfileId, key, fingerprint, paymentMethod);
                if (winner != null) return winner;
            }
            throw failure;
        }
    }

    private OrderResponse createOrderInTx(
            String buyerProfileId,
            String buyerName,
            CreateOrderRequest request,
            HouseholdAddressClient.ResolvedShippingAddress resolvedAddress,
            HouseholdAddressClient.ResolvedShippingAddress resolvedServiceAddress,
            VerifyOfferingResponse installationOffering,
            UUID installProviderId,
            String canonicalShippingAddress, String checkoutKey, String fingerprint, PaymentMethod paymentMethod) {
        Set<UUID> merchantIds = new HashSet<>();
        long total = 0L;
        Instant now = Instant.now();
        Instant quoteExpiresAt = now.plus(15, ChronoUnit.MINUTES);
        UUID orderId = UUID.randomUUID();
        List<OrderLineEntity> linesToSave = new ArrayList<>();
        List<InventoryReservationEntity> reservationsToSave = new ArrayList<>();
        int installableSkuCount = 0;

        Map<UUID, Integer> quantitiesByProduct = new TreeMap<>();
        for (OrderLineRequest item : request.items()) {
            quantitiesByProduct.merge(item.productId(), item.quantity(), Math::addExact);
        }

        Map<UUID, ProductEntity> productsById = new LinkedHashMap<>();
        for (var entry : quantitiesByProduct.entrySet()) {
            UUID productId = entry.getKey();
            int quantity = entry.getValue();
            ProductEntity product = productRepository.findById(productId)
                    .orElseThrow(() -> new DomainException(
                            CommerceErrorCode.PRODUCT_NOT_FOUND, "Product not found: " + productId));
            if (!EntityStatus.ACTIVE.name().equals(product.getStatus()))
                throw new DomainException(CommerceErrorCode.PRODUCT_NOT_FOUND);
            productsById.put(productId, product);
            if (product.isInstallable()) {
                installableSkuCount++;
            }
            merchantIds.add(product.getMerchantId());
            if (merchantIds.size() > 1) {
                throw new DomainException(CommerceErrorCode.MIXED_MERCHANT_ORDER);
            }
            MerchantEntity merchant = merchantRepository.findById(product.getMerchantId()).orElse(null);
            if (merchant == null || !EntityStatus.ACTIVE.name().equalsIgnoreCase(merchant.getStatus())) {
                throw new DomainException(CommerceErrorCode.PRODUCT_NOT_FOUND, "Merchant store is unavailable.");
            }
            if (request.installOfferingId() != null && product.isInstallable()) {
                if (quantity != 1) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "PRODUCT + INSTALLATION checkout is restricted to quantity 1 in v0.2.");
                }
                if (!providerOfferingClient.isInstallProviderAffiliated(
                        product.getMerchantId(), installProviderId)) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "Selected installation provider is neither the merchant organization nor an affiliated service partner.");
                }
                String requiredInstallCategory = product.getDefaultInstallCategory();
                String offeringCategory = installationOffering.getCategory();
                if (requiredInstallCategory == null || requiredInstallCategory.isBlank()) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "Product is missing default installation category configuration.");
                }
                if (offeringCategory == null || offeringCategory.isBlank()
                        || !requiredInstallCategory.trim().equalsIgnoreCase(offeringCategory.trim())) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "Selected installation service category does not match product installation category.");
                }
            }

            String partSource = request.items().stream()
                    .filter(item -> item.productId().equals(product.getId()))
                    .map(OrderLineRequest::partSource)
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(null);
            if (InventoryFulfillmentPolicy.shouldDecrement(partSource)) {
                InventoryEntity inv = inventoryRepository.lockByProductId(product.getId())
                        .orElseThrow(() -> new DomainException(
                                CommerceErrorCode.STOCK_INSUFFICIENT, "Inventory not found."));
                if (inv.getAvailableQty() < quantity) {
                    throw new DomainException(
                            CommerceErrorCode.STOCK_INSUFFICIENT,
                            "Insufficient stock for product " + product.getName());
                }
                inv.setAvailableQty(inv.getAvailableQty() - quantity);
                inv.setReservedQty(inv.getReservedQty() + quantity);
                inventoryRepository.save(inv);

                reservationsToSave.add(InventoryReservationEntity.builder()
                        .id(UUID.randomUUID())
                        .orderId(orderId)
                        .inventoryBalanceId(inv.getId())
                        .productId(product.getId())
                        .quantity(quantity)
                        .status(EntityStatus.ACTIVE.name())
                        .reservedAt(now)
                        .expiresAt(quoteExpiresAt)
                        .build());
            }

            long skuTotal = Math.multiplyExact(product.getUnitPrice(), quantity);
            total = Math.addExact(total, skuTotal);
        }
        if (request.installOfferingId() != null && installableSkuCount != 1) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Installation is available for exactly one installable product SKU.");
        }

        record LineGroupKey(UUID productId, UUID targetDeviceId) implements Comparable<LineGroupKey> {
            @Override
            public int compareTo(LineGroupKey other) {
                int cmp = productId.compareTo(other.productId);
                if (cmp != 0) {
                    return cmp;
                }
                if (targetDeviceId == null && other.targetDeviceId == null) {
                    return 0;
                }
                if (targetDeviceId == null) {
                    return -1;
                }
                if (other.targetDeviceId == null) {
                    return 1;
                }
                return targetDeviceId.compareTo(other.targetDeviceId);
            }
        }
        Map<LineGroupKey, Integer> quantitiesByLineKey = new TreeMap<>();
        Map<LineGroupKey, String> compatStatusByLineKey = new LinkedHashMap<>();
        Map<LineGroupKey, Boolean> compatAckByLineKey = new LinkedHashMap<>();
        for (OrderLineRequest item : request.items()) {
            ProductEntity product = productsById.get(item.productId());
            UUID targetDeviceId = item.targetDeviceId();
            String resolvedCompatibilityStatus = null;
            boolean resolvedCompatibilityAcknowledged = false;
            if (targetDeviceId != null) {
                HouseholdAddressClient.ResolvedDevice device = householdAddressClient.verifyDevice(targetDeviceId,
                        buyerProfileId);
                var compatibility = partCompatibilityService.resolve(
                        product.getId(), device.deviceType(), device.brand(), device.model());
                if (compatibility
                        .status() == PartCompatibilityEntity.CompatibilityStatus.INCOMPATIBLE) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "Target device is incompatible with the selected part.");
                }
                resolvedCompatibilityStatus = compatibility.status().name();
                if (compatibility
                        .status() == PartCompatibilityEntity.CompatibilityStatus.UNKNOWN) {
                    if (!Boolean.TRUE.equals(item.acknowledgeUnknownCompatibility())) {
                        throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                                "Part compatibility is UNKNOWN; explicit buyer risk acknowledgement is required before checkout.");
                    }
                    resolvedCompatibilityAcknowledged = true;
                }
            }
            LineGroupKey groupKey = new LineGroupKey(product.getId(), targetDeviceId);
            quantitiesByLineKey.merge(groupKey, item.quantity(), Math::addExact);
            compatStatusByLineKey.putIfAbsent(groupKey, resolvedCompatibilityStatus);
            compatAckByLineKey.merge(groupKey, resolvedCompatibilityAcknowledged, Boolean::logicalOr);
        }

        for (var lineEntry : quantitiesByLineKey.entrySet()) {
            LineGroupKey key = lineEntry.getKey();
            ProductEntity product = productsById.get(key.productId());
            int qty = lineEntry.getValue();
            long lineTotal = Math.multiplyExact(product.getUnitPrice(), qty);
            linesToSave.add(OrderLineEntity.builder()
                    .id(UUID.randomUUID())
                    .orderId(orderId)
                    .productId(product.getId())
                    .targetDeviceId(key.targetDeviceId())
                    .productName(product.getName())
                    .quantity(qty)
                    .unitPrice(product.getUnitPrice())
                    .lineTotal(lineTotal)
                    .fulfillmentStatus("PENDING")
                    .compatibilityStatus(compatStatusByLineKey.get(key))
                    .compatibilityAcknowledged(Boolean.TRUE.equals(compatAckByLineKey.get(key)))
                    .build());
        }

        OrderEntity savedOrder = orderRepository.saveAndFlush(OrderEntity.builder()
                .idempotencyKey(checkoutKey)
                .requestFingerprint(fingerprint)
                .id(orderId)
                .buyerProfileId(buyerProfileId)
                .buyerName(buyerName)
                .merchantId(merchantIds.iterator().next())
                .shippingAddress(canonicalShippingAddress)
                .shippingAddressId(resolvedAddress != null ? resolvedAddress.addressId() : null)
                .shippingRecipientName(resolvedAddress != null ? resolvedAddress.recipientName() : null)
                .shippingPhone(resolvedAddress != null ? resolvedAddress.phoneNumber() : null)
                .shippingAddressLine(resolvedAddress != null ? resolvedAddress.addressLine() : null)
                .shippingWardCode(resolvedAddress != null ? resolvedAddress.wardCode() : null)
                .shippingWardName(resolvedAddress != null ? resolvedAddress.wardName() : null)
                .shippingProvinceCode(resolvedAddress != null ? resolvedAddress.provinceCode() : null)
                .shippingProvinceName(resolvedAddress != null ? resolvedAddress.provinceName() : null)
                .shippingFormattedAddress(resolvedAddress != null ? resolvedAddress.formattedAddress() : null)
                .shippingLatitude(resolvedAddress != null ? resolvedAddress.latitude() : null)
                .shippingLongitude(resolvedAddress != null ? resolvedAddress.longitude() : null)
                .installOfferingId(request.installOfferingId())
                .bookingId(request.bookingId())
                .installProviderId(installProviderId)
                .installConsentAccepted(Boolean.TRUE.equals(request.installConsentAccepted()))
                .installConsentVersion(request.installOfferingId() != null
                        ? (request.installConsentVersion() != null && !request.installConsentVersion().isBlank()
                                ? request.installConsentVersion().trim()
                                : "v0.2-d01")
                        : null)
                .serviceAddressId(resolvedServiceAddress != null ? resolvedServiceAddress.addressId() : null)
                .preferredInstallStart(request.preferredInstallStart())
                .installAmount(installationOffering != null ? installationOffering.getBasePrice() : 0L)
                .totalAmount(Math.addExact(total,
                        installationOffering != null ? installationOffering.getBasePrice() : 0L))
                .status(paymentMethod == PaymentMethod.COD
                        ? OrderStatus.CONFIRMED.name()
                        : OrderStatus.AWAITING_PAYMENT.name())
                .paymentStatus("UNPAID")
                .paymentMethod(paymentMethod.name())
                .quoteExpiresAt(quoteExpiresAt)
                .createdAt(now)
                .updatedAt(now)
                .build());

        orderLineRepository.saveAll(linesToSave);
        reservationRepository.saveAll(reservationsToSave);
        cartDomainService.reconcileAfterOrder(buyerProfileId, linesToSave, request.installOfferingId());
        publishDomainEvent(DomainEventContracts.ORDER_CREATED, savedOrder);
        return toOrderResponse(savedOrder);
    }

    @Transactional
    public PaymentAttemptResponse createPaymentAttempt(String buyerProfileId, UUID orderId) {
        return createPaymentAttempt(buyerProfileId, orderId, null);
    }

    @Transactional
    public PaymentAttemptResponse createPaymentAttempt(String buyerProfileId, UUID orderId, String customReturnUrl) {
        return createPaymentAttempt(buyerProfileId, orderId, customReturnUrl, null);
    }

    @Transactional
    public PaymentAttemptResponse createPaymentAttempt(String buyerProfileId, UUID orderId, String customReturnUrl, String key) {
        OrderEntity order = orderRepository.lockById(orderId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        if (!order.getBuyerProfileId().equals(buyerProfileId)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "Not the owner of this order.");
        }
        String fingerprint = key == null ? null : IdempotencyService.sha256Hex(customReturnUrl == null ? "" : customReturnUrl);
        if (key != null) {
            var replay = paymentAttemptRepository.findByBuyerProfileIdAndOrderIdAndIdempotencyKey(buyerProfileId, orderId, key);
            if (replay.isPresent()) {
                verifyReplay(replay.get().getRequestFingerprint(), fingerprint);
                return toPaymentAttemptResponse(replay.get());
            }
        }
        if (PaymentMethod.fromNullable(order.getPaymentMethod()) == PaymentMethod.COD) {
            throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE,
                    "Online payment attempts are not allowed for COD orders.");
        }
        if (!OrderStatus.AWAITING_PAYMENT.name().equals(order.getStatus())) {
            throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE, "Order is already paid.");
        }
        if (Instant.now().isAfter(order.getQuoteExpiresAt())) {
            throw new DomainException(CommerceErrorCode.ORDER_QUOTE_EXPIRED);
        }
        String txnRef = "HC-" + order.getId().toString().substring(0, 8).toUpperCase()
                + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        String url = vnpayStrategy.buildPaymentUrl(
                txnRef, order.getTotalAmount(), "Thanh toan don hang " + order.getId(), customReturnUrl);
        Instant now = Instant.now();
        PaymentAttemptEntity saved = paymentAttemptRepository.save(PaymentAttemptEntity.builder()
                .buyerProfileId(buyerProfileId)
                .idempotencyKey(key)
                .requestFingerprint(fingerprint)
                .id(UUID.randomUUID())
                .orderId(order.getId())
                .txnRef(txnRef)
                .provider("VNPAY_SANDBOX")
                .amount(order.getTotalAmount())
                .status(PaymentAttemptStatus.PENDING.name())
                .paymentUrl(url)
                .createdAt(now)
                .updatedAt(now)
                .build());
        return toPaymentAttemptResponse(saved);
    }

    @Transactional
    public Map<String, String> handleVnpayIpn(Map<String, String> params) {
        if (!vnpayStrategy.verifyIpnSignature(params)) {
            return Map.of("RspCode", "97", "Message", "Invalid Checksum");
        }
        String tmnCode = params.get("vnp_TmnCode");
        if (tmnCode == null || !vnpayStrategy.getTmnCode().equals(tmnCode)) {
            return Map.of("RspCode", "97", "Message", "Invalid TmnCode");
        }
        String txnRef = params.get("vnp_TxnRef");
        String rspCode = params.getOrDefault("vnp_ResponseCode", "99");
        PaymentAttemptEntity attempt = paymentAttemptRepository.findByTxnRef(txnRef).orElse(null);
        if (attempt == null) {
            return Map.of("RspCode", "01", "Message", "Order not Found");
        }
        if (!PaymentAttemptStatus.PENDING.name().equals(attempt.getStatus())) {
            return Map.of("RspCode", "02", "Message", "Order already confirmed");
        }
        long vnpAmount;
        try {
            vnpAmount = Long.parseLong(params.getOrDefault("vnp_Amount", "-1"));
        } catch (NumberFormatException e) {
            vnpAmount = -1L;
        }
        if (vnpAmount != attempt.getAmount() * 100L) {
            return Map.of("RspCode", "04", "Message", "Invalid Amount");
        }
        OrderEntity order = orderRepository.lockById(attempt.getOrderId()).orElseThrow();
        if (!OrderStatus.AWAITING_PAYMENT.name().equals(order.getStatus())
                || !order.getQuoteExpiresAt().isAfter(Instant.now()))
            return Map.of("RspCode", "02", "Message", "Order no longer payable");
        Instant now = Instant.now();
        attempt.setResponseCode(rspCode);
        attempt.setUpdatedAt(now);

        if ("00".equals(rspCode)) {
            attempt.setStatus(PaymentAttemptStatus.SUCCEEDED.name());
            attempt.setVnpTransactionNo(params.get("vnp_TransactionNo"));
            attempt.setVnpBankTranNo(params.get("vnp_BankTranNo"));
            attempt.setVnpBankCode(params.get("vnp_BankCode"));
            attempt.setVnpPayDate(params.get("vnp_PayDate"));
            paymentAttemptRepository.save(attempt);

            order.setPaymentStatus("PAID");
            order.setStatus(OrderStatus.CONFIRMED.name());
            order.setUpdatedAt(now);
            orderRepository.save(order);

            List<OrderLineEntity> sortedLines = orderLineRepository.findByOrderId(order.getId())
                    .stream()
                    .sorted(Comparator.comparing(OrderLineEntity::getProductId))
                    .toList();
            for (OrderLineEntity line : sortedLines) {
                inventoryRepository.lockByProductId(line.getProductId()).ifPresent(inv -> {
                    inv.setReservedQty(Math.max(0, inv.getReservedQty() - line.getQuantity()));
                    inventoryRepository.save(inv);
                });
            }
            for (InventoryReservationEntity res : reservationRepository.findByOrderId(order.getId())) {
                res.setStatus("CONFIRMED");
                res.setResolvedAt(now);
                reservationRepository.save(res);
            }
            createComponentSnapshots(order, sortedLines);
            publishDomainEvent(DomainEventContracts.ORDER_PAYMENT_SUCCEEDED, order);
        } else {
            attempt.setStatus(PaymentAttemptStatus.FAILED.name());
            paymentAttemptRepository.save(attempt);
            publishDomainEvent(DomainEventContracts.ORDER_PAYMENT_FAILED, order);
        }
        return Map.of("RspCode", "00", "Message", "Confirm Success");
    }

    private void createComponentSnapshots(OrderEntity order, List<OrderLineEntity> lines) {
        OrderLineEntity installationLine = lines.stream()
                .filter(line -> productRepository.findById(line.getProductId())
                        .map(ProductEntity::isInstallable)
                        .orElse(false))
                .findFirst()
                .orElse(null);
        for (OrderLineEntity line : lines) {
            if (componentSnapshotRepository.findByOrderLineIdAndComponentType(line.getId(), "PRODUCT").isEmpty()) {
                componentSnapshotRepository.save(OrderComponentSnapshotEntity.builder()
                        .id(UUID.randomUUID())
                        .orderId(order.getId())
                        .orderLineId(line.getId())
                        .componentType("PRODUCT")
                        .allocatedGrossAmount(line.getLineTotal())
                        .allocatedDiscountAmount(0L)
                        .refundableRemainingAmount(line.getLineTotal())
                        .policyVersion("MVP-2-v1")
                        .createdAt(Instant.now())
                        .build());
            }
        }
        if (order.getInstallOfferingId() != null && installationLine != null
                && componentSnapshotRepository.findByOrderLineIdAndComponentType(
                        installationLine.getId(), "INSTALLATION").isEmpty()) {
            Instant consentTime = Instant.now();
            componentSnapshotRepository.save(OrderComponentSnapshotEntity.builder()
                    .id(UUID.randomUUID())
                    .orderId(order.getId())
                    .orderLineId(installationLine.getId())
                    .componentType("INSTALLATION")
                    .providerId(order.getInstallProviderId())
                    .serviceOfferingId(order.getInstallOfferingId())
                    .allocatedGrossAmount(order.getInstallAmount())
                    .allocatedDiscountAmount(0L)
                    .refundableRemainingAmount(order.getInstallAmount())
                    .policyVersion("MVP-2-v1")
                    .providerConsentAccepted(order.isInstallConsentAccepted())
                    .consentRecordedAt(consentTime)
                    .consentVersion(order.getInstallConsentVersion() != null
                            ? order.getInstallConsentVersion()
                            : "v0.2-d01")
                    .productReady(false)
                    .entitlementStatus("ACTIVE")
                    .installationBookingId(null)
                    .createdAt(consentTime)
                    .build());
        }
    }

    @Transactional
    public OrderResponse respondInstallationProviderConsent(
            String buyerProfileId,
            UUID orderId,
            UpdateInstallationConsentRequest request) {
        OrderEntity order = requireOwnedOrder(buyerProfileId, orderId);
        if (order.getInstallOfferingId() == null) {
            throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE,
                    "Order does not include an installation component.");
        }
        OrderLineEntity installLine = orderLineRepository.findByOrderId(orderId).stream()
                .filter(l -> productRepository.findById(l.getProductId()).map(ProductEntity::isInstallable)
                        .orElse(false))
                .findFirst()
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_LINE_NOT_FOUND));
        var installSnapshot = componentSnapshotRepository
                .lockByOrderLineIdAndComponentType(installLine.getId(), "INSTALLATION")
                .orElse(null);

        if (!request.accepted()) {
            if (installSnapshot != null) {
                String entStatus = installSnapshot.getEntitlementStatus();
                if ("SERVICE_STARTED".equalsIgnoreCase(entStatus)
                        || "SERVICE_COMPLETED".equalsIgnoreCase(entStatus)) {
                    throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE,
                            "Installation service has already started or completed and cannot be cancelled/refunded.");
                }
                if (installSnapshot.getInstallationBookingId() != null
                        && "BOOKED".equalsIgnoreCase(entStatus)) {
                    throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE,
                            "Cancel the scheduled installation booking before declining installation provider consent.");
                }
                if (!"CANCELLED_REFUNDED".equalsIgnoreCase(entStatus)) {
                    long refundAmount = installSnapshot.getRefundableRemainingAmount();
                    Instant refundNow = Instant.now();
                    installSnapshot.setEntitlementStatus("CANCELLED_REFUNDED");
                    installSnapshot.setRefundableRemainingAmount(0L);
                    installSnapshot.setProviderConsentAccepted(false);
                    componentSnapshotRepository.save(installSnapshot);
                    if (refundAmount > 0) {
                        UUID refundEventId = UUID.randomUUID();
                        installationRefundRepository.save(InstallationRefundEntity.builder()
                                .id(UUID.randomUUID())
                                .eventId(refundEventId)
                                .orderId(orderId)
                                .orderLineId(installLine.getId())
                                .amount(refundAmount)
                                .status("MANUAL_PENDING")
                                .createdAt(refundNow)
                                .build());
                        Map<String, Object> cancelData = new LinkedHashMap<>();
                        cancelData.put("orderId", orderId);
                        cancelData.put("orderLineId", installLine.getId());
                        cancelData.put("reason", "BUYER_DECLINED_PROVIDER_CHANGE");
                        cancelData.put("amount", refundAmount);
                        saveOutbox(refundEventId, "CustomerOrder", orderId,
                                "INSTALLATION_CANCELLED", cancelData, refundNow);
                    }
                }
            }
            order.setInstallConsentAccepted(false);
            order.setUpdatedAt(Instant.now());
            orderRepository.save(order);
            return toOrderResponse(order);
        }

        if (installSnapshot != null && ("CANCELLED_REFUNDED".equalsIgnoreCase(installSnapshot.getEntitlementStatus())
                || "SERVICE_STARTED".equalsIgnoreCase(installSnapshot.getEntitlementStatus())
                || "SERVICE_COMPLETED".equalsIgnoreCase(installSnapshot.getEntitlementStatus()))) {
            throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE,
                    "Installation entitlement cannot be updated in state " + installSnapshot.getEntitlementStatus());
        }

        UUID nextOfferingId = request.newInstallOfferingId() != null
                ? request.newInstallOfferingId()
                : order.getInstallOfferingId();
        VerifyOfferingResponse verified = providerOfferingClient.verify(nextOfferingId);
        if (!verified.getActive() || verified.getProviderId() == null || verified.getProviderId().isBlank()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Replacement installation offering is unavailable.");
        }
        UUID nextProviderId = UUID.fromString(verified.getProviderId());
        if (request.newProviderId() != null && !request.newProviderId().equals(nextProviderId)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Replacement provider mismatch.");
        }
        if (!providerOfferingClient.isInstallProviderAffiliated(order.getMerchantId(), nextProviderId)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Replacement installation provider is not affiliated with merchant.");
        }
        Instant now = Instant.now();
        String version = request.consentVersion() != null && !request.consentVersion().isBlank()
                ? request.consentVersion().trim()
                : "v0.2-d01-renewed";
        order.setInstallOfferingId(nextOfferingId);
        order.setInstallProviderId(nextProviderId);
        order.setInstallConsentAccepted(true);
        order.setInstallConsentVersion(version);
        order.setUpdatedAt(now);
        orderRepository.save(order);
        if (installSnapshot != null) {
            installSnapshot.setProviderId(nextProviderId);
            installSnapshot.setServiceOfferingId(nextOfferingId);
            installSnapshot.setProviderConsentAccepted(true);
            installSnapshot.setConsentRecordedAt(now);
            installSnapshot.setConsentVersion(version);
            componentSnapshotRepository.save(installSnapshot);
        }
        return toOrderResponse(order);
    }

    @Builder
    public record ClaimPartsCommand(
            UUID orderLineId,
            String customerProfileId,
            UUID targetDeviceId,
            int quantity,
            UUID bookingId,
            String claimOperationId,
            UUID expectedProductId,
            String attemptToken) {}

    @Builder
    public record ReleasePartsCommand(
            UUID orderLineId,
            String claimOperationId,
            String reason,
            String expectedAttemptToken) {}

    public record ClaimPartsResult(
            boolean claimed,
            String reason,
            UUID productId,
            String productName,
            String productSku,
            int remainingQuantity) {}

    public enum ReleaseOutcome {
        RELEASED,
        ALREADY_RELEASED,
        OPERATION_NOT_FOUND,
        STALE_ATTEMPT,
        INVALID_OPERATION
    }

    public record ReleasePartsResult(
            boolean released,
            String reason,
            int remainingQuantity,
            ReleaseOutcome outcome) {}

    private static ClaimPartsResult claimResult(
            boolean claimed, String reason, OrderLineEntity line, ProductEntity product, int remaining) {
        return new ClaimPartsResult(claimed, reason, product.getId(), line.getProductName(), product.getSku(), remaining);
    }

    private int returnedQuantity(OrderLineEntity line) {
        return returnRequestRepository.findByOrderIdOrderByCreatedAtDesc(line.getOrderId()).stream()
                .filter(r -> line.getId().equals(r.getOrderLineId()) && !"REJECTED".equalsIgnoreCase(r.getStatus()))
                .mapToInt(OrderReturnRequestEntity::getQuantity)
                .sum();
    }

    private static int remainingClaimable(OrderLineEntity line, int returnedQty) {
        return Math.max(0, line.getDeliveredQuantity() - returnedQty - line.getPartsConsumedQty());
    }

    @Transactional
    public ClaimPartsResult claimPartsOrderLine(ClaimPartsCommand cmd) {
        if (cmd == null
                || cmd.orderLineId() == null
                || cmd.customerProfileId() == null
                || cmd.customerProfileId().isBlank()
                || cmd.quantity() <= 0) {
            return new ClaimPartsResult(false, "orderLineId, customerProfileId, and positive quantity are required.", null, null, null, 0);
        }
        UUID orderLineId = cmd.orderLineId();
        String customerProfileId = cmd.customerProfileId();
        UUID targetDeviceId = cmd.targetDeviceId();
        int quantity = cmd.quantity();
        UUID bookingId = cmd.bookingId();
        UUID expectedProductId = cmd.expectedProductId();
        String normalizedOpId = (cmd.claimOperationId() == null || cmd.claimOperationId().isBlank())
                ? null
                : cmd.claimOperationId().trim();
        String normalizedAttempt = (cmd.attemptToken() == null || cmd.attemptToken().isBlank())
                ? null
                : cmd.attemptToken().trim();

        var lineOpt = orderLineRepository.lockById(orderLineId);
        if (lineOpt.isEmpty()) {
            return new ClaimPartsResult(false, "Order line not found.", null, null, null, 0);
        }
        // Always lock OrderLine before PartsClaimOperation so claim and release share the same lock order.
        PartsClaimOperationEntity existingOp = normalizedOpId != null
                ? partsClaimOperationRepository.lockByOperationId(normalizedOpId).orElse(null)
                : null;
        OrderLineEntity line = lineOpt.get();
        OrderEntity order = orderRepository.findById(line.getOrderId()).orElse(null);
        if (order == null || !order.getBuyerProfileId().equals(customerProfileId)) {
            return new ClaimPartsResult(false, "Order line does not belong to customer.", null, null, null, 0);
        }
        ProductEntity product = productRepository.findById(line.getProductId()).orElse(null);
        if (product == null) {
            return new ClaimPartsResult(false, "Product not found for order line.", line.getProductId(), line.getProductName(), null, 0);
        }
        if (ProductType.LARGE_APPLIANCE.name().equalsIgnoreCase(product.getProductType())) {
            return claimResult(false, "Whole appliances cannot be claimed as replacement parts.", line, product, 0);
        }
        if (expectedProductId != null && !expectedProductId.equals(product.getId())) {
            return claimResult(false, "Order line does not match expected purchased product.", line, product, 0);
        }
        boolean deliveredState = "DELIVERED".equals(line.getFulfillmentStatus())
                || "PARTIALLY_DELIVERED".equals(line.getFulfillmentStatus())
                || "PARTIALLY_RETURNED".equals(line.getFulfillmentStatus());
        if (!deliveredState || line.getDeliveredQuantity() <= 0) {
            return claimResult(false, "Order line must be delivered before parts usage attribution.", line, product, 0);
        }
        if (line.getTargetDeviceId() != null && !line.getTargetDeviceId().equals(targetDeviceId)) {
            return claimResult(false, "Order line was purchased for a different target device.", line, product, 0);
        }
        int returnedQty = returnedQuantity(line);
        int remaining = remainingClaimable(line, returnedQty);

        if (existingOp != null) {
            boolean sameClaim = orderLineId.equals(existingOp.getOrderLineId())
                    && Objects.equals(bookingId, existingOp.getBookingId())
                    && Objects.equals(targetDeviceId, existingOp.getTargetDeviceId())
                    && quantity == existingOp.getQuantity();
            if (!sameClaim) {
                return claimResult(false, "Conflicting claimOperationId reuse.", line, product, remaining);
            }
            if (isStaleAttemptForClaim(normalizedAttempt, existingOp.getLastAttemptToken(), existingOp.getStatus())) {
                return claimResult(false, "Stale parts claim attempt superseded by a newer attempt.", line, product, remaining);
            }
            Instant now = Instant.now();
            if ("RELEASED".equalsIgnoreCase(existingOp.getStatus())) {
                if (quantity > remaining) {
                    return claimResult(false, "Requested parts quantity exceeds remaining delivered unconsumed units (" + remaining
                                    + ").", line, product, remaining);
                }
                line.setPartsConsumedQty(line.getPartsConsumedQty() + quantity);
                orderLineRepository.saveAndFlush(line);
                existingOp.setStatus("CLAIMED");
                if (normalizedAttempt != null) {
                    existingOp.setLastAttemptToken(normalizedAttempt);
                }
                existingOp.setUpdatedAt(now);
                partsClaimOperationRepository.saveAndFlush(existingOp);
                return claimResult(true, "CLAIMED", line, product, remaining - quantity);
            }
            if (normalizedAttempt != null && !normalizedAttempt.equals(existingOp.getLastAttemptToken())) {
                // Advance attempt fence so stale compensation from an earlier attempt cannot undo a valid retry.
                existingOp.setLastAttemptToken(normalizedAttempt);
                existingOp.setUpdatedAt(now);
                partsClaimOperationRepository.saveAndFlush(existingOp);
            }
            return claimResult(true, "CLAIMED", line, product, remaining);
        }

        if (quantity > remaining) {
            return claimResult(false, "Requested parts quantity exceeds remaining delivered unconsumed units (" + remaining + ").", line, product, remaining);
        }
        Instant now = Instant.now();
        line.setPartsConsumedQty(line.getPartsConsumedQty() + quantity);
        orderLineRepository.saveAndFlush(line);
        if (normalizedOpId != null) {
            partsClaimOperationRepository.saveAndFlush(PartsClaimOperationEntity.builder()
                    .operationId(normalizedOpId)
                    .orderLineId(orderLineId)
                    .bookingId(bookingId)
                    .targetDeviceId(targetDeviceId)
                    .quantity(quantity)
                    .status("CLAIMED")
                    .lastAttemptToken(normalizedAttempt)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
        }
        return claimResult(true, "CLAIMED", line, product, remaining - quantity);
    }

    @Transactional
    public ReleasePartsResult releasePartsOrderLine(ReleasePartsCommand cmd) {
        if (cmd == null || cmd.claimOperationId() == null || cmd.claimOperationId().isBlank()) {
            return new ReleasePartsResult(false, "claimOperationId is required.", 0, ReleaseOutcome.INVALID_OPERATION);
        }
        String normalizedOpId = cmd.claimOperationId().trim();
        String normalizedExpectedAttempt = (cmd.expectedAttemptToken() == null || cmd.expectedAttemptToken().isBlank())
                ? null
                : cmd.expectedAttemptToken().trim();

        // Resolve target OrderLine without locking ClaimOperation first so lock order stays OrderLine -> ClaimOperation.
        UUID targetLineId = cmd.orderLineId() != null
                ? cmd.orderLineId()
                : partsClaimOperationRepository.findById(normalizedOpId)
                        .map(PartsClaimOperationEntity::getOrderLineId)
                        .orElse(null);
        if (targetLineId == null) {
            return new ReleasePartsResult(false, "Parts claim operation not found.", 0, ReleaseOutcome.OPERATION_NOT_FOUND);
        }
        OrderLineEntity line = orderLineRepository.lockById(targetLineId).orElse(null);
        if (line == null) {
            return new ReleasePartsResult(false, "Order line not found.", 0, ReleaseOutcome.INVALID_OPERATION);
        }
        PartsClaimOperationEntity op = partsClaimOperationRepository.lockByOperationId(normalizedOpId).orElse(null);
        if (op == null) {
            return new ReleasePartsResult(false, "Parts claim operation not found.", 0, ReleaseOutcome.OPERATION_NOT_FOUND);
        }
        if (!targetLineId.equals(op.getOrderLineId())) {
            return new ReleasePartsResult(false, "claimOperationId does not match orderLineId.", 0, ReleaseOutcome.INVALID_OPERATION);
        }
        int returnedQty = returnedQuantity(line);
        int rem = remainingClaimable(line, returnedQty);
        ReleaseOutcome attemptFence = evaluateReleaseAttempt(normalizedExpectedAttempt, op.getLastAttemptToken());
        if (attemptFence == ReleaseOutcome.STALE_ATTEMPT) {
            return new ReleasePartsResult(false, "STALE_ATTEMPT", rem, ReleaseOutcome.STALE_ATTEMPT);
        }
        if (attemptFence == ReleaseOutcome.OPERATION_NOT_FOUND) {
            return new ReleasePartsResult(false, "Expected parts claim attempt has not arrived yet.", rem, ReleaseOutcome.OPERATION_NOT_FOUND);
        }
        if ("RELEASED".equalsIgnoreCase(op.getStatus())) {
            return new ReleasePartsResult(true, "ALREADY_RELEASED", rem, ReleaseOutcome.ALREADY_RELEASED);
        }
        line.setPartsConsumedQty(Math.max(0, line.getPartsConsumedQty() - op.getQuantity()));
        orderLineRepository.saveAndFlush(line);
        op.setStatus("RELEASED");
        op.setUpdatedAt(Instant.now());
        partsClaimOperationRepository.saveAndFlush(op);
        int updatedRem = remainingClaimable(line, returnedQty);
        String resolvedReason = cmd.reason() != null && !cmd.reason().isBlank() ? cmd.reason() : "RELEASED";
        return new ReleasePartsResult(true, resolvedReason, updatedRem, ReleaseOutcome.RELEASED);
    }

    private static boolean isStaleAttemptForClaim(
            String incomingAttempt, String currentAttempt, String currentStatus) {
        if (currentAttempt == null) {
            return false;
        }
        if (incomingAttempt == null) {
            return true;
        }
        boolean incomingV1 = incomingAttempt.startsWith("v1:");
        boolean currentV1 = currentAttempt.startsWith("v1:");
        if (incomingV1 != currentV1) {
            return currentV1;
        }
        if (incomingV1) {
            int cmp = incomingAttempt.compareTo(currentAttempt);
            return "RELEASED".equalsIgnoreCase(currentStatus) ? cmp <= 0 : cmp < 0;
        }
        return "RELEASED".equalsIgnoreCase(currentStatus) && incomingAttempt.equals(currentAttempt);
    }

    private static ReleaseOutcome evaluateReleaseAttempt(String expectedAttempt, String currentAttempt) {
        if (expectedAttempt == null) {
            // Truly legacy operations have no attempt token; never let tokenless releases undo tokenized claims.
            return currentAttempt == null ? ReleaseOutcome.RELEASED : ReleaseOutcome.STALE_ATTEMPT;
        }
        if (currentAttempt == null) {
            return ReleaseOutcome.OPERATION_NOT_FOUND;
        }
        boolean expectedV1 = expectedAttempt.startsWith("v1:");
        boolean currentV1 = currentAttempt.startsWith("v1:");
        if (expectedV1 != currentV1) {
            return expectedV1 ? ReleaseOutcome.OPERATION_NOT_FOUND : ReleaseOutcome.STALE_ATTEMPT;
        }
        if (expectedV1) {
            int cmp = expectedAttempt.compareTo(currentAttempt);
            if (cmp < 0) {
                return ReleaseOutcome.STALE_ATTEMPT;
            }
            return cmp > 0 ? ReleaseOutcome.OPERATION_NOT_FOUND : ReleaseOutcome.RELEASED;
        }
        return expectedAttempt.equals(currentAttempt) ? ReleaseOutcome.RELEASED : ReleaseOutcome.STALE_ATTEMPT;
    }

    public record InstallationClaimResult(
            boolean claimed,
            String reason,
            UUID orderId,
            long installAmount,
            UUID targetDeviceId,
            UUID serviceAddressId,
            boolean productReady,
            UUID installProviderId,
            UUID installOfferingId,
            boolean consentAccepted) {}

    public record InstallationLifecycleResult(
            boolean updated,
            String reason,
            String entitlementStatus) {}

    @Transactional
    public InstallationClaimResult claimInstallationEntitlement(
            UUID orderLineId,
            String customerProfileId,
            UUID bookingId,
            UUID providerId,
            UUID serviceOfferingId) {
        if (orderLineId == null || customerProfileId == null || customerProfileId.isBlank() || bookingId == null) {
            return new InstallationClaimResult(false, "orderLineId, customerProfileId, and bookingId are required.",
                    null, 0L, null, null, false, null, null, false);
        }
        var snapOpt = componentSnapshotRepository.lockByOrderLineIdAndComponentType(orderLineId, "INSTALLATION");
        if (snapOpt.isEmpty()) {
            return new InstallationClaimResult(false, "Installation entitlement not found for orderLineId.",
                    null, 0L, null, null, false, null, null, false);
        }
        OrderComponentSnapshotEntity snap = snapOpt.get();
        OrderEntity order = orderRepository.findById(snap.getOrderId()).orElse(null);
        OrderLineEntity line = orderLineRepository.findById(orderLineId).orElse(null);
        if (order == null || line == null || !order.getBuyerProfileId().equals(customerProfileId)) {
            return new InstallationClaimResult(false, "Order line does not belong to customer.",
                    null, 0L, null, null, false, null, null, false);
        }
        if (!"PAID".equalsIgnoreCase(order.getPaymentStatus())) {
            return new InstallationClaimResult(false, "Order payment is not completed.",
                    order.getId(), snap.getAllocatedGrossAmount(), line.getTargetDeviceId(),
                    order.getServiceAddressId(), snap.isProductReady(),
                    snap.getProviderId(), snap.getServiceOfferingId(), snap.isProviderConsentAccepted());
        }
        if (!snap.isProductReady()) {
            return new InstallationClaimResult(false, "Product must be delivered before scheduling installation.",
                    order.getId(), snap.getAllocatedGrossAmount(), line.getTargetDeviceId(),
                    order.getServiceAddressId(), false,
                    snap.getProviderId(), snap.getServiceOfferingId(), snap.isProviderConsentAccepted());
        }
        if (!order.isInstallConsentAccepted() || !snap.isProviderConsentAccepted()) {
            return new InstallationClaimResult(false, "Installation provider consent is required before scheduling.",
                    order.getId(), snap.getAllocatedGrossAmount(), line.getTargetDeviceId(),
                    order.getServiceAddressId(), true,
                    snap.getProviderId(), snap.getServiceOfferingId(), false);
        }
        if (!"ACTIVE".equalsIgnoreCase(snap.getEntitlementStatus()) || snap.getInstallationBookingId() != null) {
            return new InstallationClaimResult(false,
                    "Installation entitlement is already booked or closed (" + snap.getEntitlementStatus() + ").",
                    order.getId(), snap.getAllocatedGrossAmount(), line.getTargetDeviceId(),
                    order.getServiceAddressId(), snap.isProductReady(),
                    snap.getProviderId(), snap.getServiceOfferingId(), snap.isProviderConsentAccepted());
        }
        if (providerId != null && snap.getProviderId() != null && !snap.getProviderId().equals(providerId)) {
            return new InstallationClaimResult(false, "Booking provider does not match installation entitlement.",
                    order.getId(), snap.getAllocatedGrossAmount(), line.getTargetDeviceId(),
                    order.getServiceAddressId(), snap.isProductReady(),
                    snap.getProviderId(), snap.getServiceOfferingId(), true);
        }
        if (serviceOfferingId != null && snap.getServiceOfferingId() != null
                && !snap.getServiceOfferingId().equals(serviceOfferingId)) {
            return new InstallationClaimResult(false, "Booking offering does not match installation entitlement.",
                    order.getId(), snap.getAllocatedGrossAmount(), line.getTargetDeviceId(),
                    order.getServiceAddressId(), snap.isProductReady(),
                    snap.getProviderId(), snap.getServiceOfferingId(), true);
        }
        snap.setEntitlementStatus("BOOKED");
        snap.setInstallationBookingId(bookingId);
        componentSnapshotRepository.saveAndFlush(snap);
        return new InstallationClaimResult(true, "CLAIMED",
                order.getId(), snap.getAllocatedGrossAmount(), line.getTargetDeviceId(),
                order.getServiceAddressId(), true,
                snap.getProviderId(), snap.getServiceOfferingId(), true);
    }

    @Transactional
    public InstallationLifecycleResult releaseInstallationEntitlement(UUID orderLineId, UUID bookingId, String reason) {
        if (orderLineId == null || bookingId == null) {
            return new InstallationLifecycleResult(false, "orderLineId and bookingId are required.", "UNKNOWN");
        }
        var snapOpt = componentSnapshotRepository.lockByOrderLineIdAndComponentType(orderLineId, "INSTALLATION");
        if (snapOpt.isEmpty()) {
            return new InstallationLifecycleResult(false, "Installation entitlement not found.", "NOT_FOUND");
        }
        OrderComponentSnapshotEntity snap = snapOpt.get();
        if ("BOOKED".equalsIgnoreCase(snap.getEntitlementStatus())
                && (snap.getInstallationBookingId() == null || snap.getInstallationBookingId().equals(bookingId))) {
            snap.setEntitlementStatus("ACTIVE");
            snap.setInstallationBookingId(null);
            componentSnapshotRepository.saveAndFlush(snap);
            return new InstallationLifecycleResult(true, reason != null ? reason : "RELEASED", "ACTIVE");
        }
        return new InstallationLifecycleResult(false,
                "Entitlement cannot be released from state " + snap.getEntitlementStatus(),
                snap.getEntitlementStatus());
    }

    @Transactional
    public InstallationLifecycleResult markInstallationLifecycle(
            UUID orderLineId, UUID bookingId, String lifecycleStatus, String reason) {
        if (orderLineId == null || lifecycleStatus == null || lifecycleStatus.isBlank()) {
            return new InstallationLifecycleResult(false, "orderLineId and lifecycleStatus are required.", "UNKNOWN");
        }
        var snapOpt = componentSnapshotRepository.lockByOrderLineIdAndComponentType(orderLineId, "INSTALLATION");
        if (snapOpt.isEmpty()) {
            return new InstallationLifecycleResult(false, "Installation entitlement not found.", "NOT_FOUND");
        }
        OrderComponentSnapshotEntity snap = snapOpt.get();
        if (bookingId != null && snap.getInstallationBookingId() != null
                && !snap.getInstallationBookingId().equals(bookingId)) {
            return new InstallationLifecycleResult(false, "Booking does not own this installation entitlement.",
                    snap.getEntitlementStatus());
        }
        String target = lifecycleStatus.trim().toUpperCase();
        String current = snap.getEntitlementStatus();
        // Release clears the owner and returns the entitlement to ACTIVE. A delayed
        // completion cannot claim it again. Legacy BOOKED/SERVICE_STARTED rows may lack an ID.
        if ("SERVICE_COMPLETED".equals(target) && "ACTIVE".equalsIgnoreCase(current)
                && snap.getInstallationBookingId() == null) {
            return new InstallationLifecycleResult(false, "No active installation booking.", current);
        }
        if (target.equalsIgnoreCase(current)) {
            return new InstallationLifecycleResult(true, "ALREADY_" + target, current);
        }
        if ("CANCELLED_REFUNDED".equalsIgnoreCase(current)) {
            return new InstallationLifecycleResult(false, "Entitlement is already CANCELLED_REFUNDED.", current);
        }
        boolean allowed = ("SERVICE_STARTED".equals(target)
                        && ("BOOKED".equalsIgnoreCase(current) || "ACTIVE".equalsIgnoreCase(current)))
                || ("SERVICE_COMPLETED".equals(target)
                        && ("BOOKED".equalsIgnoreCase(current)
                                || "SERVICE_STARTED".equalsIgnoreCase(current)
                                || "ACTIVE".equalsIgnoreCase(current)));
        if (!allowed) {
            return new InstallationLifecycleResult(false,
                    "Transition from " + current + " to " + target + " is not permitted.", current);
        }
        if (snap.getInstallationBookingId() == null && bookingId != null) {
            snap.setInstallationBookingId(bookingId);
        }
        snap.setEntitlementStatus(target);
        componentSnapshotRepository.saveAndFlush(snap);
        return new InstallationLifecycleResult(true, reason != null ? reason : target, target);
    }

    @Transactional
    public OrderResponse deliverAndCollectCodOrder(
            ActorContext actor,
            UUID orderId,
            DeliverCodOrderRequest request) {
        OrderEntity order = orderRepository.lockById(orderId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(order.getMerchantId()).orElse(null);
        accessPolicy.assertCanFulfillOrder(actor, merchant);
        if (PaymentMethod.fromNullable(order.getPaymentMethod()) != PaymentMethod.COD) {
            throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE,
                    "Only COD orders can be delivered via cod-deliver.");
        }
        if (OrderStatus.DELIVERED.name().equals(order.getStatus())
                && "PAID".equals(order.getPaymentStatus())) {
            return toOrderResponse(order);
        }
        if (!OrderStatus.CONFIRMED.name().equals(order.getStatus())
                || !"UNPAID".equals(order.getPaymentStatus())
                || order.getDispatchedAt() == null
                || order.getDeliveryFailedAt() != null) {
            throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE,
                    "COD order must be dispatched (CONFIRMED + UNPAID) before delivery and collection.");
        }
        if (request == null || request.collectedAmount() == null
                || request.collectedAmount().longValue() != order.getTotalAmount()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Collected COD amount must exactly match order totalAmount.");
        }

        Instant now = Instant.now();
        consumeReservations(order, now);

        String merchantName = merchant != null ? merchant.getName() : "Cửa hàng HomeCare";
        List<OrderLineEntity> lines = orderLineRepository.findByOrderId(orderId);
        for (OrderLineEntity line : lines) {
            List<String> unitKeys = new ArrayList<>(line.getQuantity());
            for (int i = 1; i <= line.getQuantity(); i++) {
                unitKeys.add(line.getId() + ":" + i);
            }
            line.setDeliveredQuantity(line.getQuantity());
            line.setDeliveredUnitKeys(String.join(",", unitKeys));
            line.setFulfillmentStatus("DELIVERED");
            line.setDeliveredAt(now);
            orderLineRepository.save(line);

            ProductEntity product = productRepository.findById(line.getProductId()).orElse(null);
            publishOrderLineDeliveredEvent(order, line, product, merchantName, unitKeys, now);
        }

        order.setStatus(OrderStatus.DELIVERED.name());
        order.setPaymentStatus("PAID");
        order.setCodCollectedAmount(order.getTotalAmount());
        order.setCodCollectedAt(now);
        order.setCodCollectedByProfileId(actor.userId());
        order.setUpdatedAt(now);
        orderRepository.save(order);
        return toOrderResponse(order);
    }

    private void consumeReservations(OrderEntity order, Instant now) {
        List<InventoryReservationEntity> reservations = reservationRepository.findByOrderId(order.getId())
                .stream()
                .sorted(Comparator.comparing(InventoryReservationEntity::getProductId))
                .toList();
        for (var reservation : reservations) {
            if (!EntityStatus.ACTIVE.name().equals(reservation.getStatus())) {
                continue;
            }
            var inventory = inventoryRepository.lockByProductId(reservation.getProductId()).orElseThrow();
            inventory.setReservedQty(inventory.getReservedQty() - reservation.getQuantity());
            inventoryRepository.save(inventory);
            reservation.setStatus("CONSUMED");
            reservation.setResolvedAt(now);
            reservationRepository.save(reservation);
        }
    }

    @Transactional
    public OrderResponse fulfillOrderLine(ActorContext actor, UUID orderId, UUID lineId) {
        return fulfillOrderLine(actor, orderId, lineId, null);
    }

    @Transactional
    public OrderResponse fulfillOrderLine(
            ActorContext actor,
            UUID orderId,
            UUID lineId,
            FulfillOrderLineRequest request) {
        OrderEntity order = orderRepository.lockById(orderId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(order.getMerchantId()).orElse(null);
        accessPolicy.assertCanFulfillOrder(actor, merchant);
        return fulfillOrderLineInternal(order, lineId, request);
    }

    private OrderResponse fulfillOrderLineInternal(
            OrderEntity order,
            UUID lineId,
            FulfillOrderLineRequest request) {
        if (PaymentMethod.fromNullable(order.getPaymentMethod()) == PaymentMethod.COD) {
            throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE,
                    "COD orders cannot be fulfilled per line; use cod-deliver to deliver and collect full payment atomically.");
        }
        UUID orderId = order.getId();
        OrderLineEntity line = orderLineRepository.findById(lineId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_LINE_NOT_FOUND));
        if (!line.getOrderId().equals(orderId)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }
        boolean deliverableStatus = "PENDING".equals(line.getFulfillmentStatus())
                || "PARTIALLY_DELIVERED".equals(line.getFulfillmentStatus())
                || "PARTIALLY_RETURNED".equals(line.getFulfillmentStatus());
        if (!"PAID".equals(order.getPaymentStatus()) || !deliverableStatus) {
            throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE,
                    "Order must be paid and order line must be PENDING, PARTIALLY_DELIVERED, or PARTIALLY_RETURNED.");
        }

        List<String> existingUnitKeys = parseUnitKeys(line.getDeliveredUnitKeys());
        Set<String> deliveredSet = new LinkedHashSet<>(existingUnitKeys);
        int alreadyDelivered = Math.max(line.getDeliveredQuantity(), deliveredSet.size());
        int remaining = line.getQuantity() - alreadyDelivered;
        if (remaining <= 0) {
            throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE,
                    "Order line is already fully delivered.");
        }

        List<String> newlyDeliveredKeys = resolveNewlyDeliveredUnitKeys(line, deliveredSet, remaining, request);
        deliveredSet.addAll(newlyDeliveredKeys);
        int totalDelivered = deliveredSet.size();

        Instant now = Instant.now();
        line.setDeliveredQuantity(totalDelivered);
        line.setDeliveredUnitKeys(String.join(",", deliveredSet));
        if (totalDelivered >= line.getQuantity()) {
            int approvedReturnedQty = returnRequestRepository.findByOrderIdOrderByCreatedAtDesc(orderId).stream()
                    .filter(r -> line.getId().equals(r.getOrderLineId()) && isCountedReturnStatus(r.getStatus()))
                    .mapToInt(OrderReturnRequestEntity::getQuantity)
                    .sum();
            if (approvedReturnedQty >= line.getQuantity()) {
                line.setFulfillmentStatus("RETURNED");
            } else if (approvedReturnedQty > 0) {
                line.setFulfillmentStatus("PARTIALLY_RETURNED");
            } else {
                line.setFulfillmentStatus("DELIVERED");
            }
            line.setDeliveredAt(now);
        } else {
            line.setFulfillmentStatus("PARTIALLY_DELIVERED");
        }
        orderLineRepository.save(line);
        componentSnapshotRepository.lockByOrderLineIdAndComponentType(line.getId(), "INSTALLATION")
                .ifPresent(snap -> {
                    if (!snap.isProductReady()) {
                        snap.setProductReady(true);
                        componentSnapshotRepository.save(snap);
                    }
                });

        ProductEntity product = productRepository.findById(line.getProductId()).orElse(null);
        String merchantName = merchantRepository.findById(order.getMerchantId())
                .map(MerchantEntity::getName)
                .orElse("Cửa hàng HomeCare");
        publishOrderLineDeliveredEvent(order, line, product, merchantName, newlyDeliveredKeys, now);

        boolean allDelivered = orderLineRepository.findByOrderId(orderId)
                .stream()
                .allMatch(l -> l.getDeliveredQuantity() >= l.getQuantity()
                        && !"PENDING".equals(l.getFulfillmentStatus())
                        && !"PARTIALLY_DELIVERED".equals(l.getFulfillmentStatus()));
        order.setStatus(allDelivered ? "DELIVERED" : "PARTIALLY_DELIVERED");
        order.setUpdatedAt(now);
        orderRepository.save(order);
        return toOrderResponse(order);
    }

    private static List<String> parseUnitKeys(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static List<String> resolveNewlyDeliveredUnitKeys(
            OrderLineEntity line,
            Set<String> alreadyDelivered,
            int remaining,
            FulfillOrderLineRequest request) {
        String prefix = line.getId() + ":";
        if (request != null && request.unitKeys() != null && !request.unitKeys().isEmpty()) {
            List<String> requested = request.unitKeys().stream()
                    .filter(Objects::nonNull)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .distinct()
                    .toList();
            if (requested.isEmpty() || requested.size() > remaining) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Delivered unitKeys count must be between 1 and " + remaining);
            }
            for (String key : requested) {
                if (!key.startsWith(prefix)) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "Invalid unitKey for order line: " + key);
                }
                int idx;
                try {
                    idx = Integer.parseInt(key.substring(prefix.length()));
                } catch (NumberFormatException ex) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "Invalid unitKey index: " + key);
                }
                if (idx < 1 || idx > line.getQuantity()) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "Unit index out of line quantity range: " + key);
                }
                if (alreadyDelivered.contains(key)) {
                    throw new DomainException(CommerceErrorCode.ORDER_INVALID_STATE,
                            "Unit already delivered: " + key);
                }
            }
            return requested;
        }
        int count = (request != null && request.quantity() != null) ? request.quantity() : remaining;
        if (count <= 0 || count > remaining) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Delivery quantity must be between 1 and " + remaining);
        }
        List<String> picked = new ArrayList<>(count);
        for (int i = 1; i <= line.getQuantity() && picked.size() < count; i++) {
            String candidate = prefix + i;
            if (!alreadyDelivered.contains(candidate)) {
                picked.add(candidate);
            }
        }
        return picked;
    }

    @Transactional
    public OrderReturnResponse createOrderReturnRequest(
            String buyerProfileId,
            UUID orderId,
            UUID lineId,
            CreateOrderReturnRequest request) {
        return createOrderReturnRequest(buyerProfileId, null, orderId, lineId, request);
    }

    @Transactional
    public OrderReturnResponse createOrderReturnRequest(
            String buyerProfileId,
            String buyerName,
            UUID orderId,
            UUID lineId,
            CreateOrderReturnRequest request) {
        OrderEntity order = orderRepository.lockById(orderId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        if (!order.getBuyerProfileId().equals(buyerProfileId)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "Not the owner of this order.");
        }
        OrderLineEntity line = orderLineRepository.lockById(lineId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_LINE_NOT_FOUND));
        if (!line.getOrderId().equals(orderId)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }
        boolean isLineDelivered = "DELIVERED".equals(line.getFulfillmentStatus())
                || "PARTIALLY_DELIVERED".equals(line.getFulfillmentStatus())
                || "PARTIALLY_RETURNED".equals(line.getFulfillmentStatus());
        if (!isLineDelivered) {
            throw new DomainException(CommerceErrorCode.ORDER_LINE_NOT_DELIVERED);
        }
        int deliveredLimit = line.getDeliveredQuantity() > 0 ? line.getDeliveredQuantity() : line.getQuantity();
        List<OrderReturnRequestEntity> existingReturns = returnRequestRepository.findByOrderIdOrderByCreatedAtDesc(orderId)
                .stream()
                .filter(r -> lineId.equals(r.getOrderLineId()) && !"REJECTED".equalsIgnoreCase(r.getStatus()))
                .toList();
        int existingReturnedQty = existingReturns.stream()
                .mapToInt(OrderReturnRequestEntity::getQuantity)
                .sum();
        int maxReturnable = Math.max(0, deliveredLimit - line.getPartsConsumedQty());
        if (request.quantity() <= 0 || existingReturnedQty + request.quantity() > maxReturnable) {
            throw new DomainException(CommerceErrorCode.RETURN_QUANTITY_EXCEEDED);
        }
        ProductEntity product = productRepository.findById(line.getProductId())
                .orElseThrow(() -> new DomainException(CommerceErrorCode.PRODUCT_NOT_FOUND));
        List<String> deliveredKeys = resolveDeliveredKeysForLine(line, deliveredLimit);
        Set<String> alreadyClaimedKeys = new LinkedHashSet<>();
        for (OrderReturnRequestEntity er : existingReturns) {
            List<String> parsed = parseUnitKeys(er.getReturnedUnitKeys());
            if (!parsed.isEmpty()) {
                alreadyClaimedKeys.addAll(parsed);
            }
        }
        List<String> unreturnedDeliveredKeys = deliveredKeys.stream()
                .filter(k -> !alreadyClaimedKeys.contains(k))
                .toList();
        List<String> selectedUnitKeys;
        if (request.unitKeys() != null && !request.unitKeys().isEmpty()) {
            List<String> normalizedKeys = request.unitKeys().stream()
                    .filter(Objects::nonNull)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            selectedUnitKeys = normalizedKeys.stream().distinct().toList();
            if (normalizedKeys.size() != selectedUnitKeys.size()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Duplicate unitKeys are not allowed.");
            }
            if (selectedUnitKeys.size() != request.quantity()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Returned unitKeys count must match quantity.");
            }
            for (String key : selectedUnitKeys) {
                if (!deliveredKeys.contains(key)) {
                    throw new DomainException(CommerceErrorCode.ORDER_LINE_NOT_DELIVERED,
                            "Unit key has not been delivered: " + key);
                }
                if (alreadyClaimedKeys.contains(key)) {
                    throw new DomainException(CommerceErrorCode.RETURN_QUANTITY_EXCEEDED,
                            "Unit key already has a return request: " + key);
                }
            }
        } else {
            if (unreturnedDeliveredKeys.size() < request.quantity()) {
                throw new DomainException(CommerceErrorCode.RETURN_QUANTITY_EXCEEDED);
            }
            boolean requiresExplicitUnitSelection = unreturnedDeliveredKeys.size() > request.quantity()
                    && ((product.getDeviceEligibility() != null && product.getDeviceEligibility() != DeviceEligibility.NONE)
                            || product.getWarrantyMonths() > 0
                            || ProductType.LARGE_APPLIANCE.name().equalsIgnoreCase(product.getProductType())
                            || ProductType.MAJOR_PART.name().equalsIgnoreCase(product.getProductType()));
            if (requiresExplicitUnitSelection) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Explicit returned unitKeys selection is required for multi-unit physical or warranty products.");
            }
            selectedUnitKeys = unreturnedDeliveredKeys.subList(0, request.quantity());
        }
        Instant deliveredAt = line.getDeliveredAt() != null ? line.getDeliveredAt() : order.getUpdatedAt();
        Instant returnDeadline = deliveredAt.plus(product.getReturnWindowDays(), ChronoUnit.DAYS);
        if (product.getReturnWindowDays() <= 0 || Instant.now().isAfter(returnDeadline)) {
            throw new DomainException(CommerceErrorCode.RETURN_WINDOW_EXPIRED);
        }

        String returnType = request.returnType().trim().toUpperCase();
        if (!"REFUND".equals(returnType) && !"EXCHANGE".equals(returnType)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }
        if ("EXCHANGE".equals(returnType) && !appProperties.getCommerce().isAllowExchangeReturns()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }

        OrderReturnRequestEntity saved = returnRequestRepository.save(OrderReturnRequestEntity.builder()
                .id(UUID.randomUUID())
                .orderId(order.getId())
                .orderLineId(line.getId())
                .productId(product.getId())
                .productName(product.getName())
                .buyerProfileId(buyerProfileId)
                .buyerName(buyerName != null ? buyerName : order.getBuyerName())
                .organizationId(order.getMerchantId())
                .returnType(returnType)
                .quantity(request.quantity())
                .returnedUnitKeys(String.join(",", selectedUnitKeys))
                .reason(request.reason().trim())
                .status("REQUESTED")
                .createdAt(Instant.now())
                .build());
        return toOrderReturnResponse(saved);
    }

    @Transactional
    public OrderReturnResponse resolveOrderReturnRequest(
            ActorContext actor,
            UUID orderId,
            UUID returnId,
            ResolveOrderReturnRequest request) {
        return resolveOrderReturnRequest(actor, orderId, returnId, request, null);
    }

    @Transactional
    public OrderReturnResponse resolveOrderReturnRequest(
            ActorContext actor,
            UUID orderId,
            UUID returnId,
            ResolveOrderReturnRequest request,
            String ifMatch) {
        OrderEntity order = orderRepository.lockById(orderId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(order.getMerchantId()).orElse(null);
        accessPolicy.assertCanResolveReturn(actor, merchant);
        return resolveOrderReturnRequestInternal(order, returnId, request, ifMatch);
    }

    private OrderReturnResponse resolveOrderReturnRequestInternal(
            OrderEntity order,
            UUID returnId,
            ResolveOrderReturnRequest request,
            String ifMatch) {
        UUID orderId = order.getId();
        OrderReturnRequestEntity ret = returnRequestRepository.findById(returnId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.RETURN_REQUEST_NOT_FOUND));
        if (!ret.getOrderId().equals(orderId)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }
        if (ifMatch != null && !ifMatch.isBlank()) {
            EtagSupport.verifyIfMatch(ifMatch, ret.getVersion());
        }
        if (!"REQUESTED".equals(ret.getStatus())) {
            throw new DomainException(CommerceErrorCode.RETURN_ALREADY_RESOLVED);
        }

        String action = request.action().trim().toUpperCase();
        Instant now = Instant.now();
        ret.setResolutionNote(request.resolutionNote());
        ret.setResolvedAt(now);

        if ("APPROVE".equals(action) || "APPROVED".equals(action)) {
            OrderLineEntity line = orderLineRepository.findById(ret.getOrderLineId()).orElseThrow();
            if ("REFUND".equalsIgnoreCase(ret.getReturnType())) {
                long refundAmount = Math.multiplyExact(line.getUnitPrice(), (long) ret.getQuantity());
                var productSnapshotOpt = componentSnapshotRepository
                        .lockByOrderLineIdAndComponentType(line.getId(), "PRODUCT");
                if (productSnapshotOpt.isPresent()) {
                    OrderComponentSnapshotEntity productSnapshot = productSnapshotOpt.get();
                    if (refundAmount > productSnapshot.getRefundableRemainingAmount()) {
                        throw new DomainException(CommerceErrorCode.RETURN_QUANTITY_EXCEEDED,
                                "Refund amount exceeds remaining refundable product component balance.");
                    }
                }
                ret.setStatus("APPROVED");
            } else {
                ret.setStatus("APPROVED");
                line.setFulfillmentStatus("EXCHANGED");
                orderLineRepository.save(line);
            }
            publishReturnApprovedEvent(order, ret, now);
        } else if ("REJECT".equals(action) || "REJECTED".equals(action)) {
            ret.setStatus("REJECTED");
        } else {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }

        return toOrderReturnResponse(returnRequestRepository.saveAndFlush(ret));
    }

    @Transactional
    public OrderReturnResponse receiveOrderReturn(
            ActorContext actor,
            UUID orderId,
            UUID returnId,
            ReceiveOrderReturnRequest request,
            String ifMatch) {
        OrderEntity order = orderRepository.lockById(orderId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(order.getMerchantId()).orElse(null);
        accessPolicy.assertCanResolveReturn(actor, merchant);
        OrderReturnRequestEntity ret = returnRequestRepository.findById(returnId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.RETURN_REQUEST_NOT_FOUND));
        if (!ret.getOrderId().equals(orderId)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }
        if (ifMatch != null && !ifMatch.isBlank()) {
            EtagSupport.verifyIfMatch(ifMatch, ret.getVersion());
        }
        if (("APPROVED_PENDING_MANUAL_REFUND".equals(ret.getStatus()) || "REFUND_FAILED".equals(ret.getStatus()))
                && ret.getReceivedAt() != null) {
            return toOrderReturnResponse(ret);
        }
        if (!"APPROVED".equals(ret.getStatus()) || !"REFUND".equalsIgnoreCase(ret.getReturnType())) {
            throw new DomainException(CommerceErrorCode.RETURN_ALREADY_RESOLVED,
                    "Return request must be in APPROVED status for REFUND before receiving physical goods.");
        }
        String condition = request.condition().trim().toUpperCase();
        if (!"RESELLABLE".equals(condition) && !"DAMAGED".equals(condition)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "condition must be RESELLABLE or DAMAGED.");
        }

        Instant now = Instant.now();
        OrderLineEntity line = orderLineRepository.findById(ret.getOrderLineId()).orElseThrow();
        int priorReceivedOrRefunded = returnRequestRepository.findByOrderIdOrderByCreatedAtDesc(orderId)
                .stream()
                .filter(r -> line.getId().equals(r.getOrderLineId())
                        && !r.getId().equals(ret.getId())
                        && isReceivedOrRefundedReturnStatus(r.getStatus()))
                .mapToInt(OrderReturnRequestEntity::getQuantity)
                .sum();
        line.setFulfillmentStatus(priorReceivedOrRefunded + ret.getQuantity() >= line.getQuantity()
                ? "RETURNED"
                : "PARTIALLY_RETURNED");
        orderLineRepository.save(line);

        if ("RESELLABLE".equals(condition) && !ret.isRestocked()) {
            inventoryRepository.lockByProductId(ret.getProductId()).ifPresent(inv -> {
                inv.setAvailableQty(Math.addExact(inv.getAvailableQty(), ret.getQuantity()));
                inventoryRepository.save(inv);
            });
            ret.setRestocked(true);
        }

        long refundAmount = Math.multiplyExact(line.getUnitPrice(), (long) ret.getQuantity());
        var productSnapshotOpt = componentSnapshotRepository
                .lockByOrderLineIdAndComponentType(line.getId(), "PRODUCT");
        if (productSnapshotOpt.isPresent()) {
            OrderComponentSnapshotEntity productSnapshot = productSnapshotOpt.get();
            if (refundAmount > productSnapshot.getRefundableRemainingAmount()) {
                throw new DomainException(CommerceErrorCode.RETURN_QUANTITY_EXCEEDED,
                        "Refund amount exceeds remaining refundable product component balance.");
            }
            productSnapshot.setRefundableRemainingAmount(
                    productSnapshot.getRefundableRemainingAmount() - refundAmount);
            componentSnapshotRepository.save(productSnapshot);
        }

        PaymentMethod paymentMethod = PaymentMethod.fromNullable(order.getPaymentMethod());
        boolean vnpayAutoRefundEnabled = paymentMethod == PaymentMethod.VNPAY
                && appProperties.getVnpay().isRefundEnabled();
        ret.setReceivedAt(now);
        ret.setReceivedByProfileId(actor.userId());
        ret.setReceivedCondition(condition);
        ret.setInspectionNote(request.inspectionNote() != null ? request.inspectionNote().trim() : null);
        ret.setStatus(vnpayAutoRefundEnabled ? "REFUND_FAILED" : "APPROVED_PENDING_MANUAL_REFUND");

        PaymentAttemptEntity paidAttempt = paymentMethod == PaymentMethod.VNPAY
                ? paymentAttemptRepository.findByOrderIdOrderByCreatedAtDesc(orderId)
                        .stream()
                        .filter(a -> PaymentAttemptStatus.SUCCEEDED.name().equals(a.getStatus()))
                        .findFirst()
                        .orElse(null)
                : null;

        refundOperationRepository.findByReturnRequestId(ret.getId())
                .orElseGet(() -> refundOperationRepository.save(RefundOperationEntity.builder()
                        .id(UUID.randomUUID())
                        .returnRequestId(ret.getId())
                        .orderId(orderId)
                        .txnRef(paidAttempt != null ? paidAttempt.getTxnRef() : null)
                        .vnpTransactionNo(paidAttempt != null ? paidAttempt.getVnpTransactionNo() : null)
                        .amount(refundAmount)
                        .status(vnpayAutoRefundEnabled ? "REFUND_FAILED" : "PENDING_MANUAL_REFUND")
                        .refundReference(generateRefundReference(ret.getId()))
                        .note(ret.getInspectionNote() != null ? ret.getInspectionNote() : ret.getResolutionNote())
                        .createdAt(now)
                        .updatedAt(now)
                        .build()));

        return toOrderReturnResponse(returnRequestRepository.saveAndFlush(ret));
    }

    private static String generateRefundReference(UUID returnId) {
        return "RF-" + returnId.toString().substring(0, 8).toUpperCase()
                + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
    }

    private static final long MANUAL_REFUND_CLAIM_WARNING_MINUTES = 15L;

    @Transactional
    public OrderReturnResponse claimManualRefund(
            ActorContext actor,
            UUID orderId,
            UUID returnId,
            String ifMatch) {
        OrderEntity order = orderRepository.lockById(orderId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(order.getMerchantId()).orElse(null);
        accessPolicy.assertCanConfirmManualRefund(actor, merchant);
        OrderReturnRequestEntity ret = returnRequestRepository.findById(returnId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.RETURN_REQUEST_NOT_FOUND));
        if (!ret.getOrderId().equals(orderId)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }
        if (ifMatch != null && !ifMatch.isBlank()) {
            EtagSupport.verifyIfMatch(ifMatch, ret.getVersion());
        }
        if ("REFUNDED".equals(ret.getStatus())) {
            throw new DomainException(CommerceErrorCode.RETURN_ALREADY_RESOLVED);
        }
        if (!"APPROVED_PENDING_MANUAL_REFUND".equals(ret.getStatus()) && !"REFUND_FAILED".equals(ret.getStatus())) {
            throw new DomainException(CommerceErrorCode.RETURN_ALREADY_RESOLVED,
                    "Return must be awaiting manual refund before claiming.");
        }
        Instant now = Instant.now();
        OrderLineEntity line = orderLineRepository.findById(ret.getOrderLineId()).orElse(null);
        long fallbackAmount = line != null ? Math.multiplyExact(line.getUnitPrice(), (long) ret.getQuantity()) : 0L;
        RefundOperationEntity refundOp = refundOperationRepository.findByReturnRequestId(ret.getId())
                .orElseGet(() -> RefundOperationEntity.builder()
                        .id(UUID.randomUUID())
                        .returnRequestId(ret.getId())
                        .orderId(orderId)
                        .amount(fallbackAmount)
                        .status("PENDING_MANUAL_REFUND")
                        .refundReference(generateRefundReference(ret.getId()))
                        .createdAt(now)
                        .updatedAt(now)
                        .build());
        if ("PROCESSING_MANUAL".equals(refundOp.getStatus())) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Manual refund is already claimed by " + refundOp.getClaimedByProfileId()
                            + ". Use takeover after verifying bank statement.");
        }
        if (refundOp.getRefundReference() == null || refundOp.getRefundReference().isBlank()) {
            refundOp.setRefundReference(generateRefundReference(ret.getId()));
        }
        long nextVersion = refundOp.getClaimVersion() + 1L;
        refundOp.setStatus("PROCESSING_MANUAL");
        refundOp.setClaimVersion(nextVersion);
        refundOp.setClaimedByProfileId(actor.userId());
        refundOp.setClaimedAt(now);
        refundOp.setClaimExpiresAt(now.plus(MANUAL_REFUND_CLAIM_WARNING_MINUTES, ChronoUnit.MINUTES));
        refundOp.setUpdatedAt(now);
        appendClaimAudit(refundOp, Map.of(
                "action", "CLAIM",
                "actorProfileId", actor.userId(),
                "claimVersion", nextVersion,
                "occurredAt", now.toString()));
        refundOperationRepository.save(refundOp);
        ret.setResolvedAt(now);
        return toOrderReturnResponse(returnRequestRepository.saveAndFlush(ret));
    }

    @Transactional
    public OrderReturnResponse takeoverManualRefund(
            ActorContext actor,
            UUID orderId,
            UUID returnId,
            TakeoverManualRefundRequest request,
            String ifMatch) {
        if (request == null || !Boolean.TRUE.equals(request.statementChecked())
                || request.note() == null || request.note().isBlank()
                || request.expectedClaimVersion() == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Takeover requires statementChecked=true, a non-blank verification note, and expectedClaimVersion.");
        }
        OrderEntity order = orderRepository.lockById(orderId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(order.getMerchantId()).orElse(null);
        accessPolicy.assertCanConfirmManualRefund(actor, merchant);
        OrderReturnRequestEntity ret = returnRequestRepository.findById(returnId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.RETURN_REQUEST_NOT_FOUND));
        if (!ret.getOrderId().equals(orderId)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }
        if (ifMatch != null && !ifMatch.isBlank()) {
            EtagSupport.verifyIfMatch(ifMatch, ret.getVersion());
        }
        if ("REFUNDED".equals(ret.getStatus())) {
            throw new DomainException(CommerceErrorCode.RETURN_ALREADY_RESOLVED);
        }
        RefundOperationEntity refundOp = refundOperationRepository.findByReturnRequestId(ret.getId())
                .orElseThrow(() -> new DomainException(CommonErrorCode.CONFLICT,
                        "Manual refund has not been claimed yet."));
        if (!"PROCESSING_MANUAL".equals(refundOp.getStatus())) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Takeover is only allowed when refund is in PROCESSING_MANUAL status.");
        }
        if (request.expectedClaimVersion().longValue() != refundOp.getClaimVersion()) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Stale expectedClaimVersion; another operator already claimed or took over this refund.");
        }
        Instant now = Instant.now();
        String previousClaimant = refundOp.getClaimedByProfileId();
        long nextVersion = refundOp.getClaimVersion() + 1L;
        refundOp.setClaimVersion(nextVersion);
        refundOp.setClaimedByProfileId(actor.userId());
        refundOp.setClaimedAt(now);
        refundOp.setClaimExpiresAt(now.plus(MANUAL_REFUND_CLAIM_WARNING_MINUTES, ChronoUnit.MINUTES));
        refundOp.setUpdatedAt(now);
        Map<String, Object> auditEntry = new LinkedHashMap<>();
        auditEntry.put("action", "TAKEOVER");
        auditEntry.put("previousActorProfileId", previousClaimant);
        auditEntry.put("actorProfileId", actor.userId());
        auditEntry.put("claimVersion", nextVersion);
        auditEntry.put("statementChecked", true);
        auditEntry.put("note", request.note().trim());
        auditEntry.put("occurredAt", now.toString());
        appendClaimAudit(refundOp, auditEntry);
        refundOperationRepository.save(refundOp);
        ret.setResolvedAt(now);
        return toOrderReturnResponse(returnRequestRepository.saveAndFlush(ret));
    }

    @Transactional
    public OrderReturnResponse confirmManualRefund(
            ActorContext actor,
            UUID orderId,
            UUID returnId,
            ConfirmManualRefundRequest request,
            String ifMatch) {
        OrderEntity order = orderRepository.lockById(orderId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(order.getMerchantId()).orElse(null);
        accessPolicy.assertCanConfirmManualRefund(actor, merchant);
        OrderReturnRequestEntity ret = returnRequestRepository.findById(returnId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.RETURN_REQUEST_NOT_FOUND));
        if (!ret.getOrderId().equals(orderId)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }
        EtagSupport.verifyIfMatch(ifMatch, ret.getVersion());
        if (!"APPROVED_PENDING_MANUAL_REFUND".equals(ret.getStatus())
                && !"REFUND_FAILED".equals(ret.getStatus())) {
            throw new DomainException(CommerceErrorCode.RETURN_ALREADY_RESOLVED);
        }
        Instant now = Instant.now();
        RefundOperationEntity refundOp = refundOperationRepository.findByReturnRequestId(ret.getId())
                .orElseGet(() -> RefundOperationEntity.builder()
                        .id(UUID.randomUUID())
                        .returnRequestId(ret.getId())
                        .orderId(orderId)
                        .amount(0L)
                        .status("PENDING_MANUAL_REFUND")
                        .refundReference(generateRefundReference(ret.getId()))
                        .createdAt(now)
                        .updatedAt(now)
                        .build());

        // P1.4: Turning OFF manualRefundClaimEnabled MUST NOT bypass ownership, claimVersion, or proof
        // for any refund already in PROCESSING_MANUAL.
        boolean enforceClaimProtocol = appProperties.getCommerce().isManualRefundClaimEnabled()
                || "PROCESSING_MANUAL".equals(refundOp.getStatus());

        if (enforceClaimProtocol) {
            if (!"PROCESSING_MANUAL".equals(refundOp.getStatus())) {
                throw new DomainException(CommonErrorCode.CONFLICT,
                        "Manual refund must be claimed (PROCESSING_MANUAL) before confirmation.");
            }
            if (!actor.userId().equals(refundOp.getClaimedByProfileId())) {
                throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                        "Only the current claim owner can confirm this manual refund.");
            }
            if (request.claimVersion() == null || request.claimVersion().longValue() != refundOp.getClaimVersion()) {
                throw new DomainException(CommonErrorCode.CONFLICT,
                        "Stale claimVersion; another operator took over this refund.");
            }
            String method = (request.refundMethod() == null || request.refundMethod().isBlank())
                    ? "BANK_TRANSFER"
                    : request.refundMethod().trim().toUpperCase();
            if (!"BANK_TRANSFER".equals(method) && !"CASH".equals(method)) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "refundMethod must be BANK_TRANSFER or CASH.");
            }
            if ("BANK_TRANSFER".equals(method) && (request.reference() == null || request.reference().isBlank())) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "External bank transfer reference is required for BANK_TRANSFER refunds.");
            }
            if (request.proofMediaId() == null) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "PRIVATE_EVIDENCE proofMediaId is required to confirm manual refund.");
            }
            commerceMediaAdapter.attachRefundProofEvidence(actor, merchant, refundOp, request.proofMediaId(), now);
            refundOp.setRefundMethod(method);
        } else {
            if (request.reference() == null || request.reference().isBlank()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Refund reference is required.");
            }
            if (request.refundMethod() != null && !request.refundMethod().isBlank()) {
                refundOp.setRefundMethod(request.refundMethod().trim().toUpperCase());
            }
            if (request.proofMediaId() != null) {
                commerceMediaAdapter.attachRefundProofEvidence(actor, merchant, refundOp, request.proofMediaId(), now);
            }
        }

        ret.setStatus("REFUNDED");
        if (request.note() != null && !request.note().isBlank()) {
            ret.setResolutionNote(request.note());
        }
        ret.setResolvedAt(now);
        OrderReturnRequestEntity saved = returnRequestRepository.saveAndFlush(ret);

        if (refundOp.getRefundReference() == null || refundOp.getRefundReference().isBlank()) {
            refundOp.setRefundReference(generateRefundReference(ret.getId()));
        }
        refundOp.setStatus("REFUNDED");
        refundOp.setProviderReference(request.reference() != null ? request.reference().trim() : null);
        refundOp.setActorProfileId(actor.userId());
        refundOp.setNote(request.note());
        refundOp.setCompletedAt(now);
        refundOp.setUpdatedAt(now);
        Map<String, Object> confirmAudit = new LinkedHashMap<>();
        confirmAudit.put("action", "CONFIRM");
        confirmAudit.put("actorProfileId", actor.userId());
        confirmAudit.put("claimVersion", refundOp.getClaimVersion());
        confirmAudit.put("refundMethod", refundOp.getRefundMethod());
        confirmAudit.put("providerReference", refundOp.getProviderReference());
        confirmAudit.put("proofMediaId", refundOp.getProofMediaId() != null ? refundOp.getProofMediaId().toString() : null);
        confirmAudit.put("occurredAt", now.toString());
        appendClaimAudit(refundOp, confirmAudit);
        refundOperationRepository.save(refundOp);

        publishRefundSucceededEvent(order, saved, now);
        return toOrderReturnResponse(saved);
    }

    private void appendClaimAudit(RefundOperationEntity refundOp, Map<String, Object> entry) {
        try {
            List<Map<String, Object>> history = new ArrayList<>();
            if (refundOp.getClaimAuditJson() != null && !refundOp.getClaimAuditJson().isBlank()) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> existing = objectMapper.readValue(refundOp.getClaimAuditJson(), List.class);
                if (existing != null) {
                    history.addAll(existing);
                }
            }
            history.add(entry);
            refundOp.setClaimAuditJson(objectMapper.writeValueAsString(history));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to append manual refund claim audit entry", ex);
        }
    }

    @Transactional
    public OrderReturnResponse retryRefund(
            ActorContext actor,
            UUID orderId,
            UUID returnId,
            String ifMatch) {
        OrderEntity order = orderRepository.lockById(orderId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(order.getMerchantId()).orElse(null);
        accessPolicy.assertCanResolveReturn(actor, merchant);
        OrderReturnRequestEntity ret = returnRequestRepository.findById(returnId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.RETURN_REQUEST_NOT_FOUND));
        if (!ret.getOrderId().equals(orderId)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }
        EtagSupport.verifyIfMatch(ifMatch, ret.getVersion());
        if (!"REFUND_FAILED".equals(ret.getStatus())) {
            throw new DomainException(CommerceErrorCode.RETURN_ALREADY_RESOLVED);
        }
        if (!appProperties.getVnpay().isRefundEnabled()) {
            ret.setStatus("APPROVED_PENDING_MANUAL_REFUND");
            ret.setResolvedAt(Instant.now());
            return toOrderReturnResponse(returnRequestRepository.saveAndFlush(ret));
        }
        return toOrderReturnResponse(ret);
    }

    private void publishRefundSucceededEvent(OrderEntity order, OrderReturnRequestEntity ret, Instant now) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderId", order.getId().toString());
        data.put("orderLineId", ret.getOrderLineId().toString());
        data.put("returnId", ret.getId().toString());
        data.put("buyerProfileId", order.getBuyerProfileId());
        data.put("productId", ret.getProductId().toString());
        data.put("quantity", ret.getQuantity());
        data.put("unitKeys", parseUnitKeys(ret.getReturnedUnitKeys()));
        data.put("returnType", ret.getReturnType());
        saveOutbox(
                UUID.randomUUID(),
                "CustomerOrder",
                order.getId(),
                DomainEventContracts.ORDER_REFUND_SUCCEEDED,
                data,
                now);
    }

    @Transactional(readOnly = true)
    public PageResponse<OrderReturnResponse> merchantReturnsPage(
            ActorContext actor, String status, int page, int size) {
        PageResponse.validate(page, size);
        if (actor.mode() != AccessMode.ORGANIZATION) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        if (!actor.hasOrgPermission(RbacConstants.PERM_ORDER_READ)
                && !actor.hasOrgPermission(RbacConstants.PERM_ORDER_RETURN_RESOLVE)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        MerchantEntity merchant = merchantRepository.findByOrganizationId(actor.organizationId()).orElse(null);
        if (merchant == null) {
            return PageResponse.of(List.of(), page, size, 0L);
        }
        accessPolicy.assertCanReadMerchantReturns(actor, merchant);
        Pageable pageable = PageRequest.of(page - 1, size,
                Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by("id")));
        String normalizedStatus = status != null && !status.isBlank() ? status.trim().toUpperCase() : null;
        var result = normalizedStatus != null
                ? returnRequestRepository.findByOrganizationIdAndStatus(actor.organizationId(), normalizedStatus,
                        pageable)
                : returnRequestRepository.findByOrganizationId(actor.organizationId(), pageable);
        return PageResponse.of(result.map(this::toOrderReturnResponse).getContent(), page, size,
                result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public PageResponse<OrderReturnResponse> listOrderReturnsPage(
            ActorContext actor, UUID orderId, int page, int size) {
        PageResponse.validate(page, size);
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        MerchantEntity merchant = merchantRepository.findById(order.getMerchantId()).orElse(null);
        if (!accessPolicy.canListOrderReturns(actor, order, merchant)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        Pageable pageable = PageRequest.of(page - 1, size,
                Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by("id")));
        var result = returnRequestRepository.findByOrderId(orderId, pageable);
        return PageResponse.of(result.map(this::toOrderReturnResponse).getContent(), page, size,
                result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public VerifyOrderLineReviewEligibilityResponse verifyOrderLineReviewEligibility(
            UUID orderLineId,
            String requesterProfileId) {
        return orderLineRepository.findById(orderLineId)
                .flatMap(line -> orderRepository.findById(line.getOrderId())
                        .filter(order -> order.getBuyerProfileId().equals(requesterProfileId)
                                && "DELIVERED".equals(line.getFulfillmentStatus()))
                        .map(order -> new VerifyOrderLineReviewEligibilityResponse(
                                true,
                                line.getId(),
                                order.getId(),
                                line.getProductId(),
                                line.getFulfillmentStatus())))
                .orElseGet(() -> new VerifyOrderLineReviewEligibilityResponse(
                        false,
                        orderLineId,
                        null,
                        null,
                        "NOT_ELIGIBLE"));
    }

    private OrderEntity requireOwnedOrder(String buyerProfileId, UUID orderId) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new DomainException(CommerceErrorCode.ORDER_NOT_FOUND));
        if (!order.getBuyerProfileId().equals(buyerProfileId)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "Not the owner of this order.");
        }
        return order;
    }

    private void publishOrderLineDeliveredEvent(
            OrderEntity order,
            OrderLineEntity line,
            ProductEntity product,
            String merchantName,
            List<String> unitKeys,
            Instant now) {
        UUID eventId = UUID.randomUUID();
        String eventType = DomainEventContracts.ORDER_LINE_DELIVERED;
        String category = product != null ? product.getCategory() : "AC";
        String brand = product != null ? product.getBrand() : "HomeCare";
        String productType = product != null ? product.getProductType() : "SMALL_PART";
        String model = product != null ? normalizeOptionalModel(product.getModel()) : null;
        String deviceEligibility = product != null && product.getDeviceEligibility() != null
                ? product.getDeviceEligibility().name()
                : DeviceEligibility.NONE.name();
        String warrantyStartTrigger = product != null && product.getWarrantyStartTrigger() != null
                ? product.getWarrantyStartTrigger().name()
                : WarrantyStartTrigger.DELIVERY_DATE.name();
        int warrantyMonths = product != null ? product.getWarrantyMonths() : 0;
        int returnWindowDays = product != null ? product.getReturnWindowDays() : 7;
        int quantityDelivered = unitKeys != null ? unitKeys.size() : 0;
        String deliveredAt = line.getDeliveredAt() != null ? line.getDeliveredAt().toString() : now.toString();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderId", order.getId());
        data.put("orderLineId", line.getId());
        data.put("targetDeviceId", line.getTargetDeviceId());
        data.put("buyerProfileId", order.getBuyerProfileId());
        data.put("buyerName", order.getBuyerName());
        data.put("organizationId", order.getMerchantId());
        data.put("merchantName", merchantName);
        data.put("productId", line.getProductId());
        data.put("productName", line.getProductName());
        data.put("category", category);
        data.put("brand", brand);
        data.put("productType", productType);
        data.put("model", model);
        data.put("deviceEligibility", deviceEligibility);
        data.put("warrantyStartTrigger", warrantyStartTrigger);
        data.put("warrantyMonths", warrantyMonths);
        data.put("returnWindowDays", returnWindowDays);
        data.put("quantityDelivered", quantityDelivered);
        data.put("unitKeys", unitKeys);
        data.put("deliveredAt", deliveredAt);
        data.put("shippingAddressId", order.getShippingAddressId());
        data.put("shippingProvinceName", order.getShippingProvinceName());
        data.put("shippingWardName", order.getShippingWardName());

        saveOutbox(eventId, "CustomerOrder", order.getId(), eventType, data, now);
    }

    private void publishReturnApprovedEvent(OrderEntity order, OrderReturnRequestEntity ret, Instant now) {
        UUID eventId = UUID.randomUUID();
        String eventType = DomainEventContracts.ORDER_RETURN_APPROVED;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("returnId", ret.getId());
        data.put("orderId", order.getId());
        data.put("orderLineId", ret.getOrderLineId());
        data.put("buyerProfileId", ret.getBuyerProfileId());
        data.put("organizationId", ret.getOrganizationId());
        data.put("productName", ret.getProductName());
        data.put("returnType", ret.getReturnType());
        data.put("quantity", ret.getQuantity());
        saveOutbox(eventId, "CustomerOrder", order.getId(), eventType, data, now);
    }

    private void publishDomainEvent(String eventType, OrderEntity order) {
        Instant now = Instant.now();
        UUID eventId = UUID.randomUUID();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderId", order.getId());
        data.put("buyerProfileId", order.getBuyerProfileId());
        data.put("totalAmount", order.getTotalAmount());
        data.put("status", order.getStatus());
        data.put("paymentStatus", order.getPaymentStatus());

        saveOutbox(eventId, "CustomerOrder", order.getId(), eventType, data, now);
    }

    private void saveOutbox(
            UUID eventId,
            String aggregateType,
            UUID aggregateId,
            String eventType,
            Map<String, Object> data,
            Instant now) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(DomainEventContracts.FIELD_EVENT_ID, eventId);
        envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, eventType);
        envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
        envelope.put(DomainEventContracts.FIELD_PRODUCER, "commerce-service");
        envelope.put("correlationId", aggregateId);
        envelope.put(DomainEventContracts.FIELD_DATA, data);

        String payload;
        try {
            payload = objectMapper.writeValueAsString(envelope);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize commerce outbox payload", e);
        }

        outboxEventRepository.save(CommerceOutboxEventEntity.builder()
                .id(eventId)
                .aggregateType(aggregateType)
                .aggregateId(aggregateId)
                .eventType(eventType)
                .routingKey(eventType)
                .payloadJson(payload)
                .status(EntityStatus.PENDING.name())
                .retryCount(0)
                .nextAttemptAt(now)
                .createdAt(now)
                .build());
    }

    private ProductResponse toProductResponse(ProductEntity p) {
        String merchantName = merchantRepository.findById(p.getMerchantId())
                .map(MerchantEntity::getName)
                .orElse("HomeCare Mall");
        InventoryEntity inv = inventoryRepository.findByProductId(p.getId()).orElse(null);
        return toProductResponse(p, merchantName, inv);
    }

    private ProductResponse toProductResponse(ProductEntity p, String merchantName, InventoryEntity inv) {
        return ProductResponse.builder()
                .id(p.getId())
                .merchantId(p.getMerchantId())
                .merchantName(merchantName)
                .sku(p.getSku())
                .name(p.getName())
                .category(p.getCategory())
                .brand(p.getBrand())
                .productType(p.getProductType())
                .warrantyMonths(p.getWarrantyMonths())
                .returnWindowDays(p.getReturnWindowDays())
                .description(p.getDescription())
                .imageUrl(p.getImageUrl())
                .unitPrice(p.getUnitPrice())
                .availableQty(inv != null ? inv.getAvailableQty() : 0)
                .reservedQty(inv != null ? inv.getReservedQty() : 0)
                .status(p.getStatus())
                .model(normalizeOptionalModel(p.getModel()))
                .deviceEligibility(p.getDeviceEligibility() != null
                        ? p.getDeviceEligibility().name()
                        : DeviceEligibility.NONE.name())
                .warrantyStartTrigger(p.getWarrantyStartTrigger() != null
                        ? p.getWarrantyStartTrigger().name()
                        : WarrantyStartTrigger.DELIVERY_DATE.name())
                .installable(p.isInstallable())
                .defaultInstallCategory(p.getDefaultInstallCategory())
                .imageMediaId(p.getImageMediaId())
                .ratingAvg(p.getRatingAvg())
                .reviewCount(p.getReviewCount())
                .build();
    }

    private static String normalizeOptionalModel(String model) {
        if (model == null) {
            return null;
        }
        String trimmed = model.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private OrderResponse toOrderResponse(OrderEntity o) {
        OrderComponentSnapshotEntity installSnap = o.getInstallOfferingId() == null ? null
                : componentSnapshotRepository.findByOrderId(o.getId()).stream()
                        .filter(s -> "INSTALLATION".equals(s.getComponentType()))
                        .findFirst()
                        .orElse(null);
        return toOrderResponse(
                o, installSnap,
                orderLineRepository.findByOrderId(o.getId()),
                paymentAttemptRepository.findByOrderIdOrderByCreatedAtDesc(o.getId()));
    }

    private OrderResponse toOrderResponse(
            OrderEntity o, OrderComponentSnapshotEntity installSnap,
            List<OrderLineEntity> orderLines,
            List<PaymentAttemptEntity> paymentAttempts) {
        List<OrderLineResponse> lines = orderLines
                .stream()
                .map(l -> OrderLineResponse.builder()
                        .id(l.getId())
                        .productId(l.getProductId())
                        .productName(l.getProductName())
                        .quantity(l.getQuantity())
                        .unitPrice(l.getUnitPrice())
                        .lineTotal(l.getLineTotal())
                        .fulfillmentStatus(l.getFulfillmentStatus())
                        .targetDeviceId(l.getTargetDeviceId())
                        .deliveredQuantity(l.getDeliveredQuantity())
                        .deliveredUnitKeys(parseUnitKeys(l.getDeliveredUnitKeys()))
                        .compatibilityStatus(l.getCompatibilityStatus())
                        .compatibilityAcknowledged(l.isCompatibilityAcknowledged())
                        .build())
                .toList();
        List<PaymentAttemptResponse> attempts = paymentAttempts
                .stream()
                .map(this::toPaymentAttemptResponse)
                .toList();
        return OrderResponse.builder()
                .id(o.getId())
                .buyerProfileId(o.getBuyerProfileId())
                .buyerName(o.getBuyerName())
                .merchantId(o.getMerchantId())
                .shippingAddress(o.getShippingAddress())
                .totalAmount(o.getTotalAmount())
                .status(o.getStatus())
                .paymentStatus(o.getPaymentStatus())
                .paymentMethod(PaymentMethod.fromNullable(o.getPaymentMethod()).name())
                .dispatchedAt(o.getDispatchedAt())
                .codCollectedAmount(o.getCodCollectedAmount())
                .codCollectedAt(o.getCodCollectedAt())
                .deliveryFailureReason(o.getDeliveryFailureReason())
                .deliveryFailureCondition(o.getDeliveryFailureCondition())
                .quoteExpiresAt(o.getQuoteExpiresAt())
                .version(o.getVersion())
                .createdAt(o.getCreatedAt())
                .updatedAt(o.getUpdatedAt())
                .lines(lines)
                .paymentAttempts(attempts)
                .shippingAddressSnapshot(o.getShippingAddressId() == null ? null
                        : new ShippingAddressSnapshotResponse(
                                o.getShippingAddressId(),
                                o.getShippingRecipientName(),
                                o.getShippingPhone(),
                                o.getShippingAddressLine(),
                                o.getShippingWardCode(),
                                o.getShippingWardName(),
                                o.getShippingProvinceCode(),
                                o.getShippingProvinceName(),
                                o.getShippingFormattedAddress(),
                                o.getShippingLatitude(),
                                o.getShippingLongitude()))
                .installOfferingId(o.getInstallOfferingId())
                .installProviderId(installSnap != null && installSnap.getProviderId() != null
                        ? installSnap.getProviderId()
                        : o.getInstallProviderId())
                .installAmount(o.getInstallAmount())
                .installConsentAccepted(o.isInstallConsentAccepted())
                .installProductReady(installSnap != null && installSnap.isProductReady())
                .installEntitlementStatus(installSnap != null ? installSnap.getEntitlementStatus() : null)
                .installBookingId(installSnap != null ? installSnap.getInstallationBookingId() : null)
                .installOrderLineId(installSnap != null ? installSnap.getOrderLineId() : null)
                .build();
    }

    private PaymentAttemptResponse toPaymentAttemptResponse(PaymentAttemptEntity a) {
        return new PaymentAttemptResponse(
                a.getId(),
                a.getOrderId(),
                a.getTxnRef(),
                a.getProvider(),
                a.getAmount(),
                a.getStatus(),
                a.getPaymentUrl(),
                a.getCreatedAt());
    }

    private OrderReturnResponse toOrderReturnResponse(OrderReturnRequestEntity r) {
        RefundOperationEntity op = refundOperationRepository.findByReturnRequestId(r.getId()).orElse(null);
        Long refundAmount = op != null ? op.getAmount() : null;
        if (refundAmount == null) {
            OrderLineEntity line = orderLineRepository.findById(r.getOrderLineId()).orElse(null);
            if (line != null) {
                refundAmount = Math.multiplyExact(line.getUnitPrice(), (long) r.getQuantity());
            }
        }
        return OrderReturnResponse.builder()
                .id(r.getId())
                .orderId(r.getOrderId())
                .orderLineId(r.getOrderLineId())
                .productId(r.getProductId())
                .productName(r.getProductName())
                .buyerProfileId(r.getBuyerProfileId())
                .buyerName(r.getBuyerName())
                .organizationId(r.getOrganizationId())
                .returnType(r.getReturnType())
                .quantity(r.getQuantity())
                .reason(r.getReason())
                .status(r.getStatus())
                .resolutionNote(r.getResolutionNote())
                .createdAt(r.getCreatedAt())
                .resolvedAt(r.getResolvedAt())
                .version(r.getVersion())
                .unitKeys(parseUnitKeys(r.getReturnedUnitKeys()))
                .receivedAt(r.getReceivedAt())
                .receivedCondition(r.getReceivedCondition())
                .inspectionNote(r.getInspectionNote())
                .refundAmount(refundAmount)
                .refundReference(op != null ? op.getRefundReference() : null)
                .refundStatus(op != null ? op.getStatus() : null)
                .refundMethod(op != null ? op.getRefundMethod() : null)
                .claimVersion(op != null ? op.getClaimVersion() : null)
                .claimedByProfileId(op != null ? op.getClaimedByProfileId() : null)
                .claimedAt(op != null ? op.getClaimedAt() : null)
                .claimExpiresAt(op != null ? op.getClaimExpiresAt() : null)
                .proofMediaId(op != null ? op.getProofMediaId() : null)
                .proofObjectKey(op != null ? op.getProofObjectKey() : null)
                .completedAt(op != null ? op.getCompletedAt() : null)
                .build();
    }

    private static boolean isReceivedOrRefundedReturnStatus(String status) {
        return "APPROVED_PENDING_MANUAL_REFUND".equalsIgnoreCase(status)
                || "REFUND_FAILED".equalsIgnoreCase(status)
                || "REFUNDED".equalsIgnoreCase(status);
    }

    public record OrganizationProductIdsResult(List<UUID> productIds, boolean truncated) {
    }

    @Transactional(readOnly = true)
    public boolean isProductOwnedByOrganization(UUID organizationId, UUID productId) {
        if (organizationId == null || productId == null) {
            return false;
        }
        return merchantRepository.findByOrganizationId(organizationId)
                .map(merchant -> productRepository.existsByIdAndMerchantId(productId, merchant.getId()))
                .orElse(false);
    }

    @Transactional(readOnly = true)
    public OrganizationProductIdsResult listProductIdsForOrganization(
            UUID organizationId, int requestedPage, int requestedLimit) {
        if (organizationId == null) {
            return new OrganizationProductIdsResult(List.of(), false);
        }
        int effectivePage = Math.max(1, requestedPage);
        int effectiveLimit = Math.max(1, Math.min(requestedLimit > 0 ? requestedLimit : 200, 200));
        var merchantOpt = merchantRepository.findByOrganizationId(organizationId);
        if (merchantOpt.isEmpty()) {
            return new OrganizationProductIdsResult(List.of(), false);
        }
        int offset = (effectivePage - 1) * effectiveLimit;
        var page = productRepository.findIdsByMerchantIdPage(
                merchantOpt.get().getId(),
                PageRequest.of(effectivePage - 1, effectiveLimit));
        boolean hasMore = (long) offset + page.getNumberOfElements() < page.getTotalElements();
        return new OrganizationProductIdsResult(page.getContent(), hasMore);
    }

    private static boolean isCountedReturnStatus(String status) {
        return isReceivedOrRefundedReturnStatus(status)
                || "APPROVED".equalsIgnoreCase(status);
    }

    private static List<String> resolveDeliveredKeysForLine(OrderLineEntity line, int deliveredLimit) {
        List<String> delivered = parseUnitKeys(line.getDeliveredUnitKeys());
        if (delivered.size() >= deliveredLimit) {
            return delivered;
        }
        List<String> out = new ArrayList<>(delivered);
        for (int i = 1; i <= deliveredLimit && out.size() < deliveredLimit; i++) {
            String key = line.getId() + ":" + i;
            if (!out.contains(key)) {
                out.add(key);
            }
        }
        return out;
    }
}
