package com.homecare.commerce.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.homecare.commerce.client.CommerceMediaAdapter;
import com.homecare.commerce.client.HouseholdAddressClient;
import com.homecare.commerce.client.ProviderOfferingClient;
import com.homecare.commerce.client.ProviderOrgClient;
import com.homecare.commerce.config.CommerceAppProperties;
import com.homecare.commerce.dto.CommerceDtos.ConfirmManualRefundRequest;
import com.homecare.commerce.dto.CommerceDtos.CreateOrderRequest;
import com.homecare.commerce.dto.CommerceDtos.CreateOrderReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.DeliverCodOrderRequest;
import com.homecare.commerce.dto.CommerceDtos.DeliveryFailedReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderLineRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderResponse;
import com.homecare.commerce.dto.CommerceDtos.OrderReturnResponse;
import com.homecare.commerce.dto.CommerceDtos.ReceiveOrderReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.ResolveOrderReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.TakeoverManualRefundRequest;
import com.homecare.commerce.entity.InventoryEntity;
import com.homecare.commerce.entity.OrderEntity;
import com.homecare.commerce.entity.OrderStatus;
import com.homecare.commerce.entity.RefundOperationEntity;
import com.homecare.commerce.repository.CommerceOutboxEventRepository;
import com.homecare.commerce.repository.InventoryRepository;
import com.homecare.commerce.repository.InventoryReservationRepository;
import com.homecare.commerce.repository.OrderRepository;
import com.homecare.commerce.repository.RefundOperationRepository;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.OrgRolePermissionMapper;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.EtagSupport;
import com.homecare.grpc.client.MediaInternalClient;
import com.homecare.media.v1.MediaItemSummary;
import com.homecare.media.v1.ReserveMediaResponse;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

@SpringBootTest
@Testcontainers
class CodConcurrencyPostgresIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Container
    @ServiceConnection
    static RabbitMQContainer rabbitmq = new RabbitMQContainer("rabbitmq:3.13-alpine");

    @Autowired CommerceDomainService service;
    @Autowired CommerceAppProperties appProperties;
    @Autowired OrderRepository orderRepository;
    @Autowired InventoryRepository inventoryRepository;
    @Autowired InventoryReservationRepository reservationRepository;
    @Autowired CommerceOutboxEventRepository outboxEventRepository;
    @Autowired RefundOperationRepository refundOperationRepository;
    @Autowired CommerceMediaAdapter commerceMediaAdapter;
    @Autowired PlatformTransactionManager transactionManager;

    @MockitoBean ProviderOrgClient providerOrgClient;
    @MockitoBean HouseholdAddressClient householdAddressClient;
    @MockitoBean ProviderOfferingClient providerOfferingClient;

    private boolean originalCodEnabled;
    private boolean originalManualRefundClaimEnabled;

    @BeforeEach
    void enableFlags() {
        originalCodEnabled = appProperties.getCommerce().isCodEnabled();
        originalManualRefundClaimEnabled = appProperties.getCommerce().isManualRefundClaimEnabled();
        appProperties.getCommerce().setCodEnabled(true);
        appProperties.getCommerce().setManualRefundClaimEnabled(true);
    }

    @AfterEach
    void restoreFlags() {
        appProperties.getCommerce().setCodEnabled(originalCodEnabled);
        appProperties.getCommerce().setManualRefundClaimEnabled(originalManualRefundClaimEnabled);
        commerceMediaAdapter.overrideClientForTest(null);
    }

    private static ActorContext personalActor(String userId) {
        return new ActorContext(userId, AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_CUSTOMER), Set.of(), Set.of(), Set.of());
    }

    private static ActorContext orgOwner(String userId, UUID orgId) {
        return new ActorContext(userId, AccessMode.ORGANIZATION, orgId,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER),
                OrgRolePermissionMapper.permissionsFor(RbacConstants.ORG_ROLE_OWNER));
    }

    private OrderResponse createCodOrder(String buyer, int qty) {
        return service.createOrder(
                buyer, "Buyer PG",
                CreateOrderRequest.builder()
                        .items(List.of(new OrderLineRequest(CommerceDataInitializer.PRODUCT_AC_FILTER_ID, qty)))
                        .shippingAddress("100 Le Loi, Q1")
                        .paymentMethod("COD")
                        .build(),
                "pg-cod-" + UUID.randomUUID());
    }

    private record RaceResult<T>(T value, Throwable error) {
        boolean succeeded() {
            return error == null;
        }
    }

    private <T> List<RaceResult<T>> runConcurrently(Callable<T> first, Callable<T> second) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<RaceResult<T>> f1 = pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                try {
                    return new RaceResult<>(first.call(), null);
                } catch (Throwable t) {
                    return new RaceResult<>(null, t);
                }
            });
            Future<RaceResult<T>> f2 = pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                try {
                    return new RaceResult<>(second.call(), null);
                } catch (Throwable t) {
                    return new RaceResult<>(null, t);
                }
            });
            return List.of(f1.get(20, TimeUnit.SECONDS), f2.get(20, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDispatchAndCancel_onlyOneTransitionWins() throws Exception {
        String buyer = "pg-dc-" + UUID.randomUUID();
        OrderResponse order = createCodOrder(buyer, 1);
        ActorContext owner = orgOwner("owner-dc", order.merchantId());

        var results = runConcurrently(
                () -> service.dispatchCodOrder(owner, order.id()),
                () -> service.cancelOrder(order.id(), personalActor(buyer)));

        long successes = results.stream().filter(RaceResult::succeeded).count();
        assertThat(successes).isEqualTo(1L);

        OrderEntity persisted = orderRepository.findById(order.id()).orElseThrow();
        if (OrderStatus.CANCELLED.name().equals(persisted.getStatus())) {
            assertThat(persisted.getDispatchedAt()).isNull();
        } else {
            assertThat(persisted.getStatus()).isEqualTo(OrderStatus.CONFIRMED.name());
            assertThat(persisted.getDispatchedAt()).isNotNull();
        }
    }

    @Test
    void concurrentCodDeliverAndDeliveryFailedReturn_neverBothPaidAndCancelled() throws Exception {
        String buyer = "pg-df-" + UUID.randomUUID();
        OrderResponse order = createCodOrder(buyer, 1);
        ActorContext owner = orgOwner("owner-df", order.merchantId());
        service.dispatchCodOrder(owner, order.id());

        var results = runConcurrently(
                () -> service.deliverAndCollectCodOrder(owner, order.id(), new DeliverCodOrderRequest(order.totalAmount(), "Paid")),
                () -> service.recordCodDeliveryFailedReturn(owner, order.id(), new DeliveryFailedReturnRequest("RESELLABLE", "Refused")));

        long successes = results.stream().filter(RaceResult::succeeded).count();
        assertThat(successes).isEqualTo(1L);

        OrderEntity persisted = orderRepository.findById(order.id()).orElseThrow();
        boolean isDeliveredPaid = OrderStatus.DELIVERED.name().equals(persisted.getStatus())
                && "PAID".equals(persisted.getPaymentStatus());
        boolean isCancelledUnpaid = OrderStatus.CANCELLED.name().equals(persisted.getStatus())
                && "UNPAID".equals(persisted.getPaymentStatus());
        assertThat(isDeliveredPaid ^ isCancelledUnpaid).isTrue();
    }

    @Test
    void concurrentCodDeliver_consumesReservationOnceAndEmitsSingleOutbox() throws Exception {
        UUID productId = CommerceDataInitializer.PRODUCT_AC_FILTER_ID;
        InventoryEntity beforeCreate = inventoryRepository.findByProductId(productId).orElseThrow();
        OrderResponse order = createCodOrder("pg-dd-" + UUID.randomUUID(), 2);
        ActorContext owner = orgOwner("owner-dd", order.merchantId());
        service.dispatchCodOrder(owner, order.id());

        var results = runConcurrently(
                () -> service.deliverAndCollectCodOrder(owner, order.id(), new DeliverCodOrderRequest(order.totalAmount(), "T1")),
                () -> service.deliverAndCollectCodOrder(owner, order.id(), new DeliverCodOrderRequest(order.totalAmount(), "T2")));

        assertThat(results.stream().filter(RaceResult::succeeded).count()).isGreaterThanOrEqualTo(1L);

        InventoryEntity after = inventoryRepository.findByProductId(productId).orElseThrow();
        assertThat(after.getAvailableQty()).isEqualTo(beforeCreate.getAvailableQty() - 2);
        assertThat(after.getReservedQty()).isEqualTo(beforeCreate.getReservedQty());

        long outboxCount = outboxEventRepository.findAll().stream()
                .filter(e -> order.id().equals(e.getAggregateId())
                        && DomainEventContracts.ORDER_LINE_DELIVERED.equals(e.getEventType()))
                .count();
        assertThat(outboxCount).isEqualTo(1L);
    }

    @Test
    void concurrentReceiveReturn_restocksOnlyOnce() throws Exception {
        UUID productId = CommerceDataInitializer.PRODUCT_AC_FILTER_ID;
        String buyer = "pg-rr-" + UUID.randomUUID();
        OrderResponse order = createCodOrder(buyer, 1);
        ActorContext owner = orgOwner("owner-rr", order.merchantId());
        service.dispatchCodOrder(owner, order.id());
        service.deliverAndCollectCodOrder(owner, order.id(), new DeliverCodOrderRequest(order.totalAmount(), "Paid"));
        InventoryEntity afterDeliver = inventoryRepository.findByProductId(productId).orElseThrow();

        OrderReturnResponse req = service.createOrderReturnRequest(
                buyer, "Buyer", order.id(), order.lines().getFirst().id(),
                new CreateOrderReturnRequest("REFUND", 1, "Concurrent receive"));
        OrderReturnResponse approved = service.resolveOrderReturnRequest(
                owner, order.id(), req.id(), new ResolveOrderReturnRequest("APPROVE", "OK"),
                EtagSupport.format(req.version()));

        var results = runConcurrently(
                () -> service.receiveOrderReturn(owner, order.id(), req.id(),
                        new ReceiveOrderReturnRequest("RESELLABLE", "T1"), null),
                () -> service.receiveOrderReturn(owner, order.id(), req.id(),
                        new ReceiveOrderReturnRequest("RESELLABLE", "T2"), null));

        assertThat(results.stream().filter(RaceResult::succeeded).count()).isGreaterThanOrEqualTo(1L);
        InventoryEntity afterReceive = inventoryRepository.findByProductId(productId).orElseThrow();
        assertThat(afterReceive.getAvailableQty()).isEqualTo(afterDeliver.getAvailableQty() + 1);
    }

    @Test
    void concurrentManualRefundClaim_onlyOneOwnerWins() throws Exception {
        String buyer = "pg-cl-" + UUID.randomUUID();
        OrderResponse order = createCodOrder(buyer, 1);
        ActorContext ownerA = orgOwner("owner-claim-A", order.merchantId());
        ActorContext ownerB = orgOwner("owner-claim-B", order.merchantId());
        service.dispatchCodOrder(ownerA, order.id());
        service.deliverAndCollectCodOrder(ownerA, order.id(), new DeliverCodOrderRequest(order.totalAmount(), "Paid"));

        OrderReturnResponse req = service.createOrderReturnRequest(
                buyer, "Buyer", order.id(), order.lines().getFirst().id(),
                new CreateOrderReturnRequest("REFUND", 1, "Concurrent claim"));
        OrderReturnResponse approved = service.resolveOrderReturnRequest(
                ownerA, order.id(), req.id(), new ResolveOrderReturnRequest("APPROVE", "OK"),
                EtagSupport.format(req.version()));
        service.receiveOrderReturn(
                ownerA, order.id(), req.id(), new ReceiveOrderReturnRequest("RESELLABLE", "OK"),
                EtagSupport.format(approved.version()));

        var results = runConcurrently(
                () -> service.claimManualRefund(ownerA, order.id(), req.id(), null),
                () -> service.claimManualRefund(ownerB, order.id(), req.id(), null));

        assertThat(results.stream().filter(RaceResult::succeeded).count()).isEqualTo(1L);
        RefundOperationEntity op = refundOperationRepository.findByReturnRequestId(req.id()).orElseThrow();
        assertThat(op.getClaimVersion()).isEqualTo(1L);
        assertThat(op.getStatus()).isEqualTo("PROCESSING_MANUAL");
    }

    @Test
    void concurrentConfirmAndTakeover_staleRequestRejected() throws Exception {
        UUID proofMediaId = UUID.randomUUID();
        MediaInternalClient mediaClient = Mockito.mock(MediaInternalClient.class);
        Mockito.when(mediaClient.reserveMedia(
                        Mockito.any(), Mockito.eq(List.of(proofMediaId)),
                        Mockito.anyString(), Mockito.any(), Mockito.eq("PRIVATE_EVIDENCE"),
                        Mockito.eq("commerce-service"), Mockito.eq("REFUND_OPERATION"), Mockito.anyString()))
                .thenReturn(ReserveMediaResponse.newBuilder()
                        .addItems(MediaItemSummary.newBuilder()
                                .setMediaId(proofMediaId.toString())
                                .setObjectKey("private-evidence/" + proofMediaId + ".png")
                                .build())
                        .build());
        commerceMediaAdapter.overrideClientForTest(mediaClient);

        String buyer = "pg-ct-" + UUID.randomUUID();
        OrderResponse order = createCodOrder(buyer, 1);
        ActorContext ownerA = orgOwner("owner-ct-A", order.merchantId());
        ActorContext ownerB = orgOwner("owner-ct-B", order.merchantId());
        service.dispatchCodOrder(ownerA, order.id());
        service.deliverAndCollectCodOrder(ownerA, order.id(), new DeliverCodOrderRequest(order.totalAmount(), "Paid"));

        OrderReturnResponse req = service.createOrderReturnRequest(
                buyer, "Buyer", order.id(), order.lines().getFirst().id(),
                new CreateOrderReturnRequest("REFUND", 1, "Confirm vs takeover"));
        OrderReturnResponse approved = service.resolveOrderReturnRequest(
                ownerA, order.id(), req.id(), new ResolveOrderReturnRequest("APPROVE", "OK"),
                EtagSupport.format(req.version()));
        OrderReturnResponse received = service.receiveOrderReturn(
                ownerA, order.id(), req.id(), new ReceiveOrderReturnRequest("RESELLABLE", "OK"),
                EtagSupport.format(approved.version()));
        OrderReturnResponse claimed = service.claimManualRefund(
                ownerA, order.id(), req.id(), EtagSupport.format(received.version()));

        var results = runConcurrently(
                () -> service.confirmManualRefund(
                        ownerA, order.id(), req.id(),
                        new ConfirmManualRefundRequest("BANK-CT-1", "Paid", "BANK_TRANSFER", proofMediaId, 1L),
                        EtagSupport.format(claimed.version())),
                () -> service.takeoverManualRefund(
                        ownerB, order.id(), req.id(),
                        new TakeoverManualRefundRequest(true, "Verified statement", 1L),
                        null));

        assertThat(results.stream().filter(RaceResult::succeeded).count()).isEqualTo(1L);
        RefundOperationEntity op = refundOperationRepository.findByReturnRequestId(req.id()).orElseThrow();
        boolean confirmWon = "REFUNDED".equals(op.getStatus()) && op.getClaimVersion() == 1L;
        boolean takeoverWon = "PROCESSING_MANUAL".equals(op.getStatus())
                && op.getClaimVersion() == 2L
                && "owner-ct-B".equals(op.getClaimedByProfileId());
        assertThat(confirmWon ^ takeoverWon).isTrue();
    }

    @Test
    void rollbackOnFailureInsideCodDeliverTx_leavesOrderInventoryAndOutboxUntouched() {
        UUID productId = CommerceDataInitializer.PRODUCT_AC_FILTER_ID;
        OrderResponse order = createCodOrder("pg-rb-" + UUID.randomUUID(), 1);
        ActorContext owner = orgOwner("owner-rb", order.merchantId());
        service.dispatchCodOrder(owner, order.id());

        InventoryEntity beforeTx = inventoryRepository.findByProductId(productId).orElseThrow();
        long outboxBefore = outboxEventRepository.findAll().stream()
                .filter(e -> order.id().equals(e.getAggregateId())
                        && DomainEventContracts.ORDER_LINE_DELIVERED.equals(e.getEventType()))
                .count();

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> tx.execute(status -> {
            service.deliverAndCollectCodOrder(owner, order.id(), new DeliverCodOrderRequest(order.totalAmount(), "Will rollback"));
            throw new IllegalStateException("Simulated crash before PostgreSQL commit");
        })).isInstanceOf(IllegalStateException.class);

        OrderEntity afterRollback = orderRepository.findById(order.id()).orElseThrow();
        assertThat(afterRollback.getStatus()).isEqualTo(OrderStatus.CONFIRMED.name());
        assertThat(afterRollback.getPaymentStatus()).isEqualTo("UNPAID");
        InventoryEntity invAfter = inventoryRepository.findByProductId(productId).orElseThrow();
        assertThat(invAfter.getAvailableQty()).isEqualTo(beforeTx.getAvailableQty());
        assertThat(invAfter.getReservedQty()).isEqualTo(beforeTx.getReservedQty());
        long outboxAfter = outboxEventRepository.findAll().stream()
                .filter(e -> order.id().equals(e.getAggregateId())
                        && DomainEventContracts.ORDER_LINE_DELIVERED.equals(e.getEventType()))
                .count();
        assertThat(outboxAfter).isEqualTo(outboxBefore);
    }
}
