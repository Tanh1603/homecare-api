package com.homecare.commerce.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.homecare.commerce.client.HouseholdAddressClient;
import com.homecare.commerce.client.ProviderOfferingClient;
import com.homecare.commerce.client.ProviderOrgClient;
import com.homecare.commerce.config.CommerceAppProperties;
import com.homecare.commerce.dto.CommerceDtos.CreateOrderRequest;
import com.homecare.commerce.dto.CommerceDtos.DeliveryFailedReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderLineRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderResponse;
import com.homecare.commerce.entity.InventoryEntity;
import com.homecare.commerce.entity.InventoryReservationEntity;
import com.homecare.commerce.entity.OrderEntity;
import com.homecare.commerce.entity.OrderStatus;
import com.homecare.commerce.entity.PaymentMethod;
import com.homecare.commerce.exception.CommerceErrorCode;
import com.homecare.commerce.repository.InventoryRepository;
import com.homecare.commerce.repository.InventoryReservationRepository;
import com.homecare.commerce.repository.OrderRepository;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.DomainException;
import com.homecare.common.idempotency.IdempotencyService;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.OrgRolePermissionMapper;
import com.homecare.common.security.RbacConstants;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@ActiveProfiles("test")
class CodOrderLifecycleTest {

    @MockitoBean
    private ProviderOrgClient providerOrgClient;

    @MockitoBean
    private HouseholdAddressClient householdAddressClient;

    @MockitoBean
    private ProviderOfferingClient providerOfferingClient;

    @Autowired
    private CommerceDomainService service;

    @Autowired
    private CommerceAppProperties appProperties;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private InventoryRepository inventoryRepository;

    @Autowired
    private InventoryReservationRepository reservationRepository;

    @Autowired
    private UnpaidOrderExpiryJob unpaidOrderExpiryJob;

    @Autowired
    private ObjectMapper objectMapper;

    private boolean originalCodEnabled;

    @BeforeEach
    void captureFlags() {
        originalCodEnabled = appProperties.getCommerce().isCodEnabled();
        appProperties.getCommerce().setCodEnabled(true);
    }

    @AfterEach
    void restoreFlags() {
        appProperties.getCommerce().setCodEnabled(originalCodEnabled);
    }

    private static ActorContext personalActor(String userId) {
        return new ActorContext(
                userId,
                AccessMode.PERSONAL,
                null,
                Set.of(RbacConstants.ROLE_CUSTOMER),
                Set.of(),
                Set.of(),
                Set.of());
    }

    private static ActorContext merchantActor(UUID orgId) {
        return new ActorContext(
                "org-staff-" + orgId,
                AccessMode.ORGANIZATION,
                orgId,
                Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER),
                OrgRolePermissionMapper.permissionsFor(RbacConstants.ORG_ROLE_OWNER));
    }

    private CreateOrderRequest codRequest(UUID productId, int qty) {
        return CreateOrderRequest.builder()
                .items(List.of(new OrderLineRequest(productId, qty)))
                .shippingAddress("123 Nguyen Hue, Q1, HCM")
                .paymentMethod(PaymentMethod.COD.name())
                .build();
    }

    @Test
    void createOrder_codDisabled_rejectsNewCodOrder() {
        appProperties.getCommerce().setCodEnabled(false);
        String buyer = "buyer-" + UUID.randomUUID();
        UUID productId = CommerceDataInitializer.PRODUCT_AC_FILTER_ID;

        assertThatThrownBy(() -> service.createOrder(buyer, "Buyer", codRequest(productId, 1), "key-" + UUID.randomUUID()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommerceErrorCode.ORDER_INVALID_STATE.name());
    }

    @Test
    void createOrder_cod_createsConfirmedUnpaidAndReservesStock() {
        String buyer = "buyer-" + UUID.randomUUID();
        UUID productId = CommerceDataInitializer.PRODUCT_AC_FILTER_ID;
        InventoryEntity before = inventoryRepository.findByProductId(productId).orElseThrow();

        OrderResponse order = service.createOrder(buyer, "Buyer", codRequest(productId, 2), "key-" + UUID.randomUUID());

        assertThat(order.paymentMethod()).isEqualTo("COD");
        assertThat(order.status()).isEqualTo(OrderStatus.CONFIRMED.name());
        assertThat(order.paymentStatus()).isEqualTo("UNPAID");
        assertThat(order.dispatchedAt()).isNull();

        InventoryEntity after = inventoryRepository.findByProductId(productId).orElseThrow();
        assertThat(after.getAvailableQty()).isEqualTo(before.getAvailableQty() - 2);
        assertThat(after.getReservedQty()).isEqualTo(before.getReservedQty() + 2);

        List<InventoryReservationEntity> reservations = reservationRepository.findByOrderId(order.id());
        assertThat(reservations).hasSize(1);
        assertThat(reservations.getFirst().getStatus()).isEqualTo(EntityStatus.ACTIVE.name());
    }

    @Test
    void createOrder_codWithInstallOrBooking_rejected() {
        String buyer = "buyer-" + UUID.randomUUID();
        UUID productId = CommerceDataInitializer.PRODUCT_AC_FILTER_ID;

        CreateOrderRequest withBooking = CreateOrderRequest.builder()
                .items(List.of(new OrderLineRequest(productId, 1)))
                .shippingAddress("123 Nguyen Hue")
                .bookingId(UUID.randomUUID())
                .paymentMethod("COD")
                .build();

        assertThatThrownBy(() -> service.createOrder(buyer, "Buyer", withBooking, "key-" + UUID.randomUUID()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommerceErrorCode.ORDER_INVALID_STATE.name());
    }

    @Test
    void createOrder_legacyVnpayFingerprintPreservedAndSwitchToCodConflicts() throws Exception {
        String buyer = "buyer-" + UUID.randomUUID();
        String key = "legacy-key-" + UUID.randomUUID();
        UUID productId = CommerceDataInitializer.PRODUCT_AC_FILTER_ID;

        CreateOrderRequest legacyReq = new CreateOrderRequest(
                List.of(new OrderLineRequest(productId, 1)),
                "45 Le Loi, Q1");
        OrderResponse created = service.createOrder(buyer, "Buyer", legacyReq, key);
        assertThat(created.paymentMethod()).isEqualTo("VNPAY");
        assertThat(created.status()).isEqualTo(OrderStatus.AWAITING_PAYMENT.name());

        // Retry with explicit "VNPAY" must replay same order
        CreateOrderRequest explicitVnpay = CreateOrderRequest.builder()
                .items(List.of(new OrderLineRequest(productId, 1)))
                .shippingAddress("45 Le Loi, Q1")
                .paymentMethod("VNPAY")
                .build();
        OrderResponse replayed = service.createOrder(buyer, "Buyer", explicitVnpay, key);
        assertThat(replayed.id()).isEqualTo(created.id());

        // Switching same key to COD must fail with 409 IDEMPOTENCY_KEY_REUSED
        CreateOrderRequest switchedToCod = CreateOrderRequest.builder()
                .items(List.of(new OrderLineRequest(productId, 1)))
                .shippingAddress("45 Le Loi, Q1")
                .paymentMethod("COD")
                .build();
        assertThatThrownBy(() -> service.createOrder(buyer, "Buyer", switchedToCod, key))
                .isInstanceOf(IdempotencyService.IdempotencyException.class);
    }

    @Test
    void createOrder_existingCodReplaySucceedsAfterCodDisabled() {
        String buyer = "buyer-" + UUID.randomUUID();
        String key = "cod-replay-" + UUID.randomUUID();
        UUID productId = CommerceDataInitializer.PRODUCT_AC_FILTER_ID;
        CreateOrderRequest req = codRequest(productId, 1);

        OrderResponse created = service.createOrder(buyer, "Buyer", req, key);

        // Kill-switch turned OFF after order creation
        appProperties.getCommerce().setCodEnabled(false);

        OrderResponse replayed = service.createOrder(buyer, "Buyer", req, key);
        assertThat(replayed.id()).isEqualTo(created.id());
        assertThat(replayed.paymentMethod()).isEqualTo("COD");
    }

    @Test
    void createPaymentAttempt_codOrder_rejected() {
        String buyer = "buyer-" + UUID.randomUUID();
        OrderResponse order = service.createOrder(buyer, "Buyer", codRequest(CommerceDataInitializer.PRODUCT_AC_FILTER_ID, 1), "key-" + UUID.randomUUID());

        assertThatThrownBy(() -> service.createPaymentAttempt(buyer, order.id(), null, "pay-" + UUID.randomUUID()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommerceErrorCode.ORDER_INVALID_STATE.name());
    }

    @Test
    void unpaidOrderExpiryJob_excludesCodOrders() {
        String buyer = "buyer-" + UUID.randomUUID();
        OrderResponse order = service.createOrder(buyer, "Buyer", codRequest(CommerceDataInitializer.PRODUCT_AC_FILTER_ID, 1), "key-" + UUID.randomUUID());

        OrderEntity entity = orderRepository.findById(order.id()).orElseThrow();
        entity.setQuoteExpiresAt(Instant.now().minusSeconds(3600));
        orderRepository.saveAndFlush(entity);

        unpaidOrderExpiryJob.expire();
        service.expireOrder(order.id(), Instant.now());

        OrderEntity reloaded = orderRepository.findById(order.id()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(OrderStatus.CONFIRMED.name());
        assertThat(reloaded.getPaymentStatus()).isEqualTo("UNPAID");
    }

    @Test
    void cancelCodOrder_beforeDispatchReleasesStock_afterDispatchRejected() {
        String buyer = "buyer-" + UUID.randomUUID();
        UUID productId = CommerceDataInitializer.PRODUCT_AC_FILTER_ID;
        InventoryEntity initial = inventoryRepository.findByProductId(productId).orElseThrow();

        OrderResponse order1 = service.createOrder(buyer, "Buyer", codRequest(productId, 1), "key-" + UUID.randomUUID());
        OrderResponse cancelled = service.cancelOrder(order1.id(), personalActor(buyer));
        assertThat(cancelled.status()).isEqualTo(OrderStatus.CANCELLED.name());

        InventoryEntity afterCancel = inventoryRepository.findByProductId(productId).orElseThrow();
        assertThat(afterCancel.getAvailableQty()).isEqualTo(initial.getAvailableQty());
        assertThat(afterCancel.getReservedQty()).isEqualTo(initial.getReservedQty());

        // Second order: dispatch then try cancel -> rejected
        OrderResponse order2 = service.createOrder(buyer, "Buyer", codRequest(productId, 1), "key-" + UUID.randomUUID());
        InventoryEntity beforeDispatch = inventoryRepository.findByProductId(productId).orElseThrow();
        OrderResponse dispatched = service.dispatchCodOrder(merchantActor(order2.merchantId()), order2.id());
        assertThat(dispatched.dispatchedAt()).isNotNull();

        InventoryEntity afterDispatch = inventoryRepository.findByProductId(productId).orElseThrow();
        assertThat(afterDispatch.getAvailableQty()).isEqualTo(beforeDispatch.getAvailableQty());
        assertThat(afterDispatch.getReservedQty()).isEqualTo(beforeDispatch.getReservedQty());

        assertThatThrownBy(() -> service.cancelOrder(order2.id(), personalActor(buyer)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommerceErrorCode.ORDER_INVALID_STATE.name());
    }

    @Test
    void deliveryFailedReturn_resellableRestocks_damagedDoesNotRestock() {
        String buyer = "buyer-" + UUID.randomUUID();
        UUID productId = CommerceDataInitializer.PRODUCT_AC_FILTER_ID;
        InventoryEntity initial = inventoryRepository.findByProductId(productId).orElseThrow();

        // Resellable
        OrderResponse orderResellable = service.createOrder(buyer, "Buyer", codRequest(productId, 2), "key-" + UUID.randomUUID());
        // Cannot record failed delivery before dispatch
        assertThatThrownBy(() -> service.recordCodDeliveryFailedReturn(
                merchantActor(orderResellable.merchantId()),
                orderResellable.id(),
                new DeliveryFailedReturnRequest("RESELLABLE", "Customer unreachable")))
                .isInstanceOf(DomainException.class);

        service.dispatchCodOrder(merchantActor(orderResellable.merchantId()), orderResellable.id());
        OrderResponse failedResellable = service.recordCodDeliveryFailedReturn(
                merchantActor(orderResellable.merchantId()),
                orderResellable.id(),
                new DeliveryFailedReturnRequest("RESELLABLE", "Customer unreachable"));
        assertThat(failedResellable.status()).isEqualTo(OrderStatus.CANCELLED.name());

        InventoryEntity afterResellable = inventoryRepository.findByProductId(productId).orElseThrow();
        assertThat(afterResellable.getAvailableQty()).isEqualTo(initial.getAvailableQty());
        assertThat(afterResellable.getReservedQty()).isEqualTo(initial.getReservedQty());

        // Damaged
        OrderResponse orderDamaged = service.createOrder(buyer, "Buyer", codRequest(productId, 2), "key-" + UUID.randomUUID());
        service.dispatchCodOrder(merchantActor(orderDamaged.merchantId()), orderDamaged.id());
        OrderResponse failedDamaged = service.recordCodDeliveryFailedReturn(
                merchantActor(orderDamaged.merchantId()),
                orderDamaged.id(),
                new DeliveryFailedReturnRequest("DAMAGED", "Box crushed in transit"));
        assertThat(failedDamaged.status()).isEqualTo(OrderStatus.CANCELLED.name());

        InventoryEntity afterDamaged = inventoryRepository.findByProductId(productId).orElseThrow();
        assertThat(afterDamaged.getAvailableQty()).isEqualTo(initial.getAvailableQty() - 2);
        assertThat(afterDamaged.getReservedQty()).isEqualTo(initial.getReservedQty());
    }
}
