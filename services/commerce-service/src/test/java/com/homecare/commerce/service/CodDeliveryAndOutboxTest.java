package com.homecare.commerce.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.homecare.commerce.client.HouseholdAddressClient;
import com.homecare.commerce.client.ProviderOfferingClient;
import com.homecare.commerce.client.ProviderOrgClient;
import com.homecare.commerce.config.CommerceAppProperties;
import com.homecare.commerce.dto.CommerceDtos.CreateOrderRequest;
import com.homecare.commerce.dto.CommerceDtos.DeliverCodOrderRequest;
import com.homecare.commerce.dto.CommerceDtos.DeliveryFailedReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderLineRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderResponse;
import com.homecare.commerce.entity.CommerceOutboxEventEntity;
import com.homecare.commerce.entity.InventoryEntity;
import com.homecare.commerce.entity.InventoryReservationEntity;
import com.homecare.commerce.entity.OrderStatus;
import com.homecare.commerce.exception.CommerceErrorCode;
import com.homecare.commerce.repository.CommerceOutboxEventRepository;
import com.homecare.commerce.repository.InventoryRepository;
import com.homecare.commerce.repository.InventoryReservationRepository;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.OrgRolePermissionMapper;
import com.homecare.common.security.RbacConstants;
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

@SpringBootTest
@ActiveProfiles("test")
class CodDeliveryAndOutboxTest {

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
    private InventoryRepository inventoryRepository;

    @Autowired
    private InventoryReservationRepository reservationRepository;

    @Autowired
    private CommerceOutboxEventRepository outboxEventRepository;

    private boolean originalCodEnabled;

    @BeforeEach
    void enableCod() {
        originalCodEnabled = appProperties.getCommerce().isCodEnabled();
        appProperties.getCommerce().setCodEnabled(true);
    }

    @AfterEach
    void restoreFlags() {
        appProperties.getCommerce().setCodEnabled(originalCodEnabled);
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

    private OrderResponse createCodOrder(int qty) {
        return service.createOrder(
                "buyer-" + UUID.randomUUID(),
                "Buyer COD",
                CreateOrderRequest.builder()
                        .items(List.of(new OrderLineRequest(CommerceDataInitializer.PRODUCT_AC_FILTER_ID, qty)))
                        .shippingAddress("100 Le Loi, Q1")
                        .paymentMethod("COD")
                        .build(),
                "cod-key-" + UUID.randomUUID());
    }

    @Test
    void fulfillOrderLine_blockedForCodOrder() {
        OrderResponse order = createCodOrder(1);
        ActorContext merchant = merchantActor(order.merchantId());
        service.dispatchCodOrder(merchant, order.id());

        assertThatThrownBy(() -> service.fulfillOrderLine(merchant, order.id(), order.lines().getFirst().id(), null))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommerceErrorCode.ORDER_INVALID_STATE.name());
    }

    @Test
    void deliverAndCollectCodOrder_requiresDispatchAndExactAmount() {
        OrderResponse order = createCodOrder(2);
        ActorContext merchant = merchantActor(order.merchantId());

        // Not yet dispatched -> rejected
        assertThatThrownBy(() -> service.deliverAndCollectCodOrder(
                merchant, order.id(), new DeliverCodOrderRequest(order.totalAmount(), "Collected")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommerceErrorCode.ORDER_INVALID_STATE.name());

        service.dispatchCodOrder(merchant, order.id());

        // Partial / mismatched collectedAmount -> rejected
        assertThatThrownBy(() -> service.deliverAndCollectCodOrder(
                merchant, order.id(), new DeliverCodOrderRequest(order.totalAmount() - 1000L, "Short")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());
    }

    @Test
    void deliverAndCollectCodOrder_atomicDeliveryPaymentReservationAndOutbox_andIdempotentReplay() {
        UUID productId = CommerceDataInitializer.PRODUCT_AC_FILTER_ID;
        InventoryEntity beforeCreate = inventoryRepository.findByProductId(productId).orElseThrow();
        OrderResponse order = createCodOrder(2);
        ActorContext merchant = merchantActor(order.merchantId());
        service.dispatchCodOrder(merchant, order.id());

        // Turn off COD flag — existing COD orders must still be deliverable!
        appProperties.getCommerce().setCodEnabled(false);

        OrderResponse delivered = service.deliverAndCollectCodOrder(
                merchant, order.id(), new DeliverCodOrderRequest(order.totalAmount(), "Paid cash"));

        assertThat(delivered.status()).isEqualTo(OrderStatus.DELIVERED.name());
        assertThat(delivered.paymentStatus()).isEqualTo("PAID");
        assertThat(delivered.codCollectedAmount()).isEqualTo(order.totalAmount());
        assertThat(delivered.codCollectedAt()).isNotNull();
        assertThat(delivered.lines()).hasSize(1);
        assertThat(delivered.lines().getFirst().fulfillmentStatus()).isEqualTo("DELIVERED");
        assertThat(delivered.lines().getFirst().deliveredQuantity()).isEqualTo(2);
        assertThat(delivered.lines().getFirst().deliveredUnitKeys()).hasSize(2);

        InventoryEntity afterDeliver = inventoryRepository.findByProductId(productId).orElseThrow();
        assertThat(afterDeliver.getAvailableQty()).isEqualTo(beforeCreate.getAvailableQty() - 2);
        assertThat(afterDeliver.getReservedQty()).isEqualTo(beforeCreate.getReservedQty());

        List<InventoryReservationEntity> reservations = reservationRepository.findByOrderId(order.id());
        assertThat(reservations).allMatch(r -> "CONSUMED".equals(r.getStatus()));

        List<CommerceOutboxEventEntity> deliveredEvents = outboxEventRepository.findAll().stream()
                .filter(e -> order.id().equals(e.getAggregateId())
                        && DomainEventContracts.ORDER_LINE_DELIVERED.equals(e.getEventType()))
                .toList();
        assertThat(deliveredEvents).hasSize(1);

        // Idempotent replay: no duplicate stock deduction or outbox rows
        OrderResponse replayed = service.deliverAndCollectCodOrder(
                merchant, order.id(), new DeliverCodOrderRequest(order.totalAmount(), "Retry"));
        assertThat(replayed.status()).isEqualTo(OrderStatus.DELIVERED.name());

        InventoryEntity afterReplay = inventoryRepository.findByProductId(productId).orElseThrow();
        assertThat(afterReplay.getReservedQty()).isEqualTo(afterDeliver.getReservedQty());

        long deliveredEventCount = outboxEventRepository.findAll().stream()
                .filter(e -> order.id().equals(e.getAggregateId())
                        && DomainEventContracts.ORDER_LINE_DELIVERED.equals(e.getEventType()))
                .count();
        assertThat(deliveredEventCount).isEqualTo(1L);
    }

    @Test
    void deliverAndCollectCodOrder_afterDeliveryFailedReturn_rejected() {
        OrderResponse order = createCodOrder(1);
        ActorContext merchant = merchantActor(order.merchantId());
        service.dispatchCodOrder(merchant, order.id());
        service.recordCodDeliveryFailedReturn(
                merchant, order.id(), new DeliveryFailedReturnRequest("RESELLABLE", "Refused"));

        assertThatThrownBy(() -> service.deliverAndCollectCodOrder(
                merchant, order.id(), new DeliverCodOrderRequest(order.totalAmount(), "Late")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommerceErrorCode.ORDER_INVALID_STATE.name());
    }
}
