package com.homecare.commerce.service;

import com.homecare.common.error.DomainException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.homecare.commerce.client.ProviderOrgClient;
import com.homecare.commerce.controller.CommerceController;
import com.homecare.commerce.client.ProviderOfferingClient;
import com.homecare.commerce.client.HouseholdAddressClient;
import com.homecare.commerce.service.CommerceDomainService.ClaimPartsCommand;
import com.homecare.commerce.service.CommerceDomainService.ReleasePartsCommand;
import com.homecare.commerce.dto.CommerceDtos.ConfirmManualRefundRequest;
import com.homecare.commerce.dto.CommerceDtos.CreateOrderRequest;
import com.homecare.commerce.dto.CommerceDtos.CreateOrderReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.FulfillOrderLineRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderLineRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderResponse;
import com.homecare.commerce.dto.CommerceDtos.OrderReturnResponse;
import com.homecare.commerce.dto.CommerceDtos.PaymentAttemptResponse;
import com.homecare.commerce.dto.CommerceDtos.ProductResponse;
import com.homecare.commerce.dto.CommerceDtos.ReceiveOrderReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.ResolveOrderReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.UpdateInstallationConsentRequest;
import com.homecare.commerce.entity.InventoryEntity;
import com.homecare.commerce.entity.InventoryReservationEntity;
import com.homecare.commerce.entity.OrderEntity;
import com.homecare.commerce.entity.PartCompatibilityEntity;
import com.homecare.commerce.entity.PartCompatibilityEntity.CompatibilityStatus;
import com.homecare.commerce.entity.ProductEntity;
import com.homecare.commerce.entity.CommerceOutboxEventEntity;
import com.homecare.commerce.repository.CommerceOutboxEventRepository;
import com.homecare.commerce.repository.CommerceProcessedEventRepository;
import com.homecare.commerce.repository.InventoryRepository;
import com.homecare.commerce.repository.InventoryReservationRepository;
import com.homecare.commerce.repository.MerchantRepository;
import com.homecare.commerce.repository.OrderLineRepository;
import com.homecare.commerce.repository.OrderRepository;
import com.homecare.commerce.repository.OrderReturnRequestRepository;
import com.homecare.commerce.repository.PartCompatibilityRepository;
import com.homecare.commerce.repository.PartsClaimOperationRepository;
import com.homecare.commerce.repository.ProductRepository;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.idempotency.IdempotencyService;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.OrgRolePermissionMapper;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.CorrelationIdSupport;
import com.homecare.common.web.EtagSupport;
import com.homecare.common.web.servlet.ServletApiResponseFactory;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import com.homecare.commerce.exception.CommerceErrorCode;
import com.homecare.commerce.repository.InstallationRefundRepository;
import com.homecare.commerce.repository.OrderComponentSnapshotRepository;
import com.homecare.provider.v1.VerifyOfferingResponse;
import jakarta.persistence.EntityManagerFactory;

@SpringBootTest
@ActiveProfiles("test")
class CommerceAndVnpayTest {

    @Test
    @Transactional
    void orderQueryCount(@Autowired EntityManagerFactory emf,
            @Autowired OrderRepository orders) {
        String buyer = UUID.randomUUID().toString();
        Instant now = Instant.now();
        for (int i = 0; i < 20; i++) {
            orders.save(OrderEntity.builder()
                    .id(UUID.randomUUID()).buyerProfileId(buyer).merchantId(CommerceDataInitializer.MERCHANT_1_ID)
                    .shippingAddress("test").installOfferingId(UUID.randomUUID()).status("AWAITING_PAYMENT")
                    .paymentStatus("PENDING").quoteExpiresAt(now.plusSeconds(300)).createdAt(now).updatedAt(now).build());
        }
        orders.flush();
        var stats = emf.unwrap(SessionFactory.class).getStatistics();
        boolean enabled = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            long before = stats.getPrepareStatementCount();
            var page = service.ordersPage(personalActor(buyer), null, null, null, 1, 20);
            assertThat(page.items()).hasSize(20);
            assertThat(stats.getPrepareStatementCount() - before).isEqualTo(5L);
        } finally {
            stats.setStatisticsEnabled(enabled);
        }
    }

    @MockitoBean
    private ProviderOrgClient providerOrgClient;

    @MockitoBean
    private HouseholdAddressClient householdAddressClient;

    @MockitoBean
    private ProviderOfferingClient providerOfferingClient;

    @Autowired
    private InstallationRefundRepository installationRefundRepository;

    @Autowired
    private OrderComponentSnapshotRepository componentSnapshotRepository;

    @Autowired
    private PartCompatibilityRepository partCompatibilityRepository;

    @Autowired
    private CommerceDomainService service;

    @Autowired
    private VnpaySandboxStrategy vnpayStrategy;

    @Autowired
    private InventoryReservationRepository reservationRepository;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private InventoryRepository inventoryRepository;

    @Autowired
    private OrderLineRepository orderLineRepository;

    @Autowired
    private PartsClaimOperationRepository partsClaimOperationRepository;

    @Autowired
    private MerchantRepository merchantRepository;

    @Autowired
    private CommerceOutboxEventRepository outboxEventRepository;

    @Autowired
    private OrderReturnRequestRepository returnRequestRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void productionOrderPathRejectsIncompatibleTargetDeviceLinkAndAllowsUnknown() {
        UUID targetDeviceId = UUID.randomUUID();
        when(householdAddressClient.verifyDevice(targetDeviceId, "buyer-compat"))
                .thenReturn(new HouseholdAddressClient.ResolvedDevice(
                        targetDeviceId, "AC", "Daikin", "FTKF25"));

        partCompatibilityRepository.saveAndFlush(PartCompatibilityEntity.builder()
                .id(UUID.randomUUID())
                .partProductId(CommerceDataInitializer.PRODUCT_AC_FILTER_ID)
                .deviceType("AC")
                .deviceBrand("Daikin")
                .deviceModel("FTKF25")
                .compatibilityStatus(CompatibilityStatus.INCOMPATIBLE)
                .source("TEST_CURATED")
                .version("test")
                .build());

        assertThatThrownBy(() -> service.createOrder(
                "buyer-compat",
                new CreateOrderRequest(
                        List.of(OrderLineRequest.builder()
                                .productId(CommerceDataInitializer.PRODUCT_AC_FILTER_ID)
                                .quantity(1)
                                .targetDeviceId(targetDeviceId)
                                .build()),
                        "100 Nguyễn Thị Minh Khai, Q3")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");

        // D-09: UNKNOWN compatibility rejected without explicit buyer acknowledgement
        UUID unknownDeviceId = UUID.randomUUID();
        when(householdAddressClient.verifyDevice(unknownDeviceId, "buyer-compat"))
                .thenReturn(new HouseholdAddressClient.ResolvedDevice(
                        unknownDeviceId, "AC", "Samsung", "UNMAPPED-MODEL"));
        assertThatThrownBy(() -> service.createOrder(
                "buyer-compat",
                new CreateOrderRequest(
                        List.of(OrderLineRequest.builder()
                                .productId(CommerceDataInitializer.PRODUCT_AC_FILTER_ID)
                                .quantity(1)
                                .targetDeviceId(unknownDeviceId)
                                .build()),
                        "100 Nguyễn Thị Minh Khai, Q3")))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("UNKNOWN");

        // D-09: UNKNOWN compatibility succeeds with explicit buyer acknowledgement
        OrderResponse unknownOrder = service.createOrder(
                "buyer-compat",
                new CreateOrderRequest(
                        List.of(new OrderLineRequest(
                                CommerceDataInitializer.PRODUCT_AC_FILTER_ID, 1, unknownDeviceId, null, true)),
                        "100 Nguyễn Thị Minh Khai, Q3"));
        assertThat(unknownOrder.lines().getFirst().compatibilityStatus()).isEqualTo("UNKNOWN");
        assertThat(unknownOrder.lines().getFirst().compatibilityAcknowledged()).isTrue();

        // D-09: compatibility dependency failure must fail closed (never coerced to UNKNOWN)
        UUID failedLookupDeviceId = UUID.randomUUID();
        when(householdAddressClient.verifyDevice(failedLookupDeviceId, "buyer-compat"))
                .thenThrow(new DomainException(CommerceErrorCode.HOUSEHOLD_SERVICE_UNAVAILABLE));
        assertThatThrownBy(() -> service.createOrder(
                "buyer-compat",
                new CreateOrderRequest(
                        List.of(new OrderLineRequest(
                                CommerceDataInitializer.PRODUCT_AC_FILTER_ID, 1, failedLookupDeviceId, null, true)),
                        "100 Nguyễn Thị Minh Khai, Q3")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("HOUSEHOLD_SERVICE_UNAVAILABLE");
    }

    @Autowired ServletApiResponseFactory responses;

    private CommerceController coldController() {
        return new CommerceController(service, null, providerOrgClient, null, responses);
    }

    @Test
    void orderKeySurvivesColdControllerAndRejectsPayloadChange() {
        var jwt = Jwt.withTokenValue("buyer")
                .header("alg", "none").subject("replay-buyer").build();
        var http = new MockHttpServletRequest();
        http.setAttribute(CorrelationIdSupport.REQUEST_ATTRIBUTE, "test-id");
        String key = UUID.randomUUID().toString();
        var lines = List.of(new OrderLineRequest(CommerceDataInitializer.PRODUCT_AC_FILTER_ID, 1));
        var body = new CreateOrderRequest(lines, "100 Test Street");
        UUID id = coldController().createOrder(jwt, null, key, body, http).getBody().data().id();
        assertThat(coldController().createOrder(jwt, null, key, body, http).getBody().data().id()).isEqualTo(id);
        assertThat(reservationRepository.findByOrderId(id)).hasSize(1);
        assertThatThrownBy(() -> coldController().createOrder(jwt, null, key,
                new CreateOrderRequest(lines, "200 Test Street"), http))
                .isInstanceOf(IdempotencyService.IdempotencyException.class);
    }

    @Test
    void paymentKeySurvivesColdControllerAndAllowsNewOperation() {
        var jwt = Jwt.withTokenValue("buyer")
                .header("alg", "none").subject("payment-replay").build();
        var http = new MockHttpServletRequest();
        http.setAttribute(CorrelationIdSupport.REQUEST_ATTRIBUTE, "test-id");
        String key = UUID.randomUUID().toString();
        var lines = List.of(new OrderLineRequest(CommerceDataInitializer.PRODUCT_AC_FILTER_ID, 1));
        var id = service.createOrder(jwt.getSubject(), new CreateOrderRequest(lines, "100 Test Street")).id();
        var ref = coldController().createPaymentAttempt(jwt, null, id, null, key, http).getBody().data().txnRef();
        assertThat(coldController().createPaymentAttempt(jwt, null, id, null, key, http).getBody().data().txnRef()).isEqualTo(ref);
        assertThat(coldController().createPaymentAttempt(jwt, null, id, null, UUID.randomUUID().toString(), http)
                .getBody().data().txnRef()).isNotEqualTo(ref);
    }

    @Test
    void deliveredEventPreservesTargetDeviceLinkForPartOrders() throws Exception {
        UUID targetDeviceId = UUID.randomUUID();
        partCompatibilityRepository.deleteAll();
        when(householdAddressClient.verifyDevice(targetDeviceId, "buyer-delivery-link"))
                .thenReturn(new HouseholdAddressClient.ResolvedDevice(
                        targetDeviceId, "AC", "Daikin", "FTKF25"));

        OrderResponse order = service.createOrder(
                "buyer-delivery-link",
                new CreateOrderRequest(
                        List.of(new OrderLineRequest(
                                CommerceDataInitializer.PRODUCT_AC_FILTER_ID, 1, targetDeviceId, null, true)),
                        "100 Nguyễn Thị Minh Khai, Q3"));
        payOrderViaVnpay("buyer-delivery-link", order.id());
        service.fulfillOrderLine(
                orgOwnerActor("demo-organization", CommerceDataInitializer.MERCHANT_1_ID),
                order.id(),
                order.lines().getFirst().id());

        CommerceOutboxEventEntity delivered = outboxEventRepository.findAll().stream()
                .filter(event -> order.id().equals(event.getAggregateId())
                        && DomainEventContracts.ORDER_LINE_DELIVERED.equals(event.getEventType()))
                .findFirst()
                .orElseThrow();

        assertThat(new ObjectMapper().readTree(delivered.getPayloadJson())
                .path("data").path("targetDeviceId").asString())
                .isEqualTo(targetDeviceId.toString());
    }

    @Test
    void warmAndColdReplayReadThePaidResource() {
        var jwt = Jwt.withTokenValue("buyer").header("alg", "none").subject("warm-replay").build();
        var http = new MockHttpServletRequest();
        http.setAttribute(CorrelationIdSupport.REQUEST_ATTRIBUTE, "test-id");
        String key = UUID.randomUUID().toString();
        var body = new CreateOrderRequest(List.of(new OrderLineRequest(CommerceDataInitializer.PRODUCT_AC_FILTER_ID, 1)), "Test Street");
        var warm = coldController();
        var id = warm.createOrder(jwt, null, key, body, http).getBody().data().id();
        var attempt = warm.createPaymentAttempt(jwt, null, id, null, key, http).getBody().data();
        confirmPayment(attempt);
        for (var client : List.of(warm, coldController())) {
            assertThat(client.createOrder(jwt, null, key, body, http).getBody().data().paymentStatus()).isEqualTo("PAID");
            assertThat(client.createPaymentAttempt(jwt, null, id, null, key, http).getBody().data().status()).isEqualTo("SUCCEEDED");
        }
        assertThatThrownBy(() -> warm.createOrder(jwt, null, "short", body, http))
                .isInstanceOf(IdempotencyService.IdempotencyException.class);
    }

    private void payOrderViaVnpay(String buyerProfileId, UUID orderId) {
        confirmPayment(service.createPaymentAttempt(buyerProfileId, orderId));
    }

    private void confirmPayment(PaymentAttemptResponse attempt) {
        var params = new HashMap<String, String>();
        params.put("vnp_TxnRef", attempt.txnRef());
        params.put("vnp_Amount", Long.toString(attempt.amount() * 100));
        params.put("vnp_ResponseCode", "00");
        params.put("vnp_TmnCode", "HOMECARE01");
        params.put("vnp_SecureHash", vnpayStrategy.signParamsForTest(params));
        assertThat(service.handleVnpayIpn(params).get("RspCode")).isEqualTo("00");
    }

    @Test
    void enforcesSingleMerchantReservesStockVerifiesVnpayIpnAndFulfillsOrderLines() {
        assertThat(service.productsPage(null, null, null, null, null, null, null, 1, 20).pagination().totalItems())
                .isGreaterThanOrEqualTo(13);

        assertThatThrownBy(() -> service.createOrder(
                "buyer-1",
                new CreateOrderRequest(
                        List.of(
                                new OrderLineRequest(CommerceDataInitializer.PRODUCT_AC_FILTER_ID, 1),
                                new OrderLineRequest(CommerceDataInitializer.PRODUCT_RO_CORE_ID, 1)),
                        "100 Nguyễn Thị Minh Khai, Q3")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("MIXED_MERCHANT_ORDER");

        OrderResponse order = service.createOrder(
                "buyer-1",
                new CreateOrderRequest(
                        List.of(new OrderLineRequest(CommerceDataInitializer.PRODUCT_AC_FILTER_ID, 2)),
                        "100 Nguyễn Thị Minh Khai, Q3"));

        assertThat(order.totalAmount()).isEqualTo(370_000L);
        assertThat(order.status()).isEqualTo("AWAITING_PAYMENT");
        assertThat(order.merchantId()).isEqualTo(CommerceDataInitializer.MERCHANT_1_ID);

        List<InventoryReservationEntity> activeRes = reservationRepository.findByOrderId(order.id());
        assertThat(activeRes).hasSize(1);
        assertThat(activeRes.getFirst().getStatus()).isEqualTo(EntityStatus.ACTIVE.name());

        PaymentAttemptResponse attempt = service.createPaymentAttempt(
                "buyer-1", order.id(), "homecare://payment-result");
        assertThat(attempt.paymentUrl()).contains("vnp_SecureHash=");
        assertThat(attempt.paymentUrl()).contains("vnp_ReturnUrl=homecare%3A%2F%2Fpayment-result");

        Map<String, String> ipnParams = new HashMap<>();
        ipnParams.put("vnp_TxnRef", attempt.txnRef());
        ipnParams.put("vnp_Amount", String.valueOf(attempt.amount() * 100L));
        ipnParams.put("vnp_ResponseCode", "00");
        ipnParams.put("vnp_TmnCode", "HOMECARE01");
        ipnParams.put("vnp_SecureHash", vnpayStrategy.signParamsForTest(ipnParams));

        Map<String, String> ipnResult = service.handleVnpayIpn(ipnParams);
        assertThat(ipnResult.get("RspCode")).isEqualTo("00");

        OrderResponse paidOrder = service.getOrderForPortal(personalActor("buyer-1"), order.id());
        assertThat(paidOrder.paymentStatus()).isEqualTo("PAID");
        assertThat(paidOrder.status()).isEqualTo("CONFIRMED");

        List<InventoryReservationEntity> confirmedRes = reservationRepository.findByOrderId(order.id());
        assertThat(confirmedRes.getFirst().getStatus()).isEqualTo("CONFIRMED");
        assertThat(outboxEventRepository.findAll()).isNotEmpty();

        OrderResponse delivered = service.fulfillOrderLine(
                adminActor("admin-1"), order.id(), paidOrder.lines().getFirst().id());
        assertThat(delivered.status()).isEqualTo("DELIVERED");
        assertThat(service.verifyOrderLineReviewEligibility(
                paidOrder.lines().getFirst().id(), "buyer-1").eligible()).isTrue();
    }

    @Test
    void supportsOrderReturnAndRefundForSmallPartsAndToolsWithinReturnWindow() {
        ProductResponse beforeOrder = service.getProduct(CommerceDataInitializer.PRODUCT_WRENCH_SCREW_KIT_ID);
        assertThat(beforeOrder.productType()).isEqualTo("TOOL");
        assertThat(beforeOrder.warrantyMonths()).isZero();
        assertThat(beforeOrder.returnWindowDays()).isEqualTo(15);
        int initialStock = beforeOrder.availableQty();

        OrderResponse order = service.createOrder(
                "buyer-return-1",
                new CreateOrderRequest(
                        List.of(new OrderLineRequest(CommerceDataInitializer.PRODUCT_WRENCH_SCREW_KIT_ID, 2)),
                        "88 Điện Biên Phủ, Bình Thạnh"));
        var lineId = order.lines().getFirst().id();

        assertThatThrownBy(() -> service.createOrderReturnRequest(
                "buyer-return-1",
                order.id(),
                lineId,
                new CreateOrderReturnRequest("REFUND", 1, "Chưa giao hàng nhưng bấm trả")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("ORDER_LINE_NOT_DELIVERED");

        ActorContext merchantOwner = orgOwnerActor("demo-organization", CommerceDataInitializer.MERCHANT_1_ID);
        assertThatThrownBy(() -> service.fulfillOrderLine(merchantOwner, order.id(), lineId))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("ORDER_INVALID_STATE");

        PaymentAttemptResponse attempt = service.createPaymentAttempt("buyer-return-1", order.id());
        Map<String, String> ipnParams = new HashMap<>();
        ipnParams.put("vnp_TxnRef", attempt.txnRef());
        ipnParams.put("vnp_Amount", String.valueOf(attempt.amount() * 100L));
        ipnParams.put("vnp_ResponseCode", "00");
        ipnParams.put("vnp_TmnCode", "HOMECARE01");
        ipnParams.put("vnp_SecureHash", vnpayStrategy.signParamsForTest(ipnParams));
        assertThat(service.handleVnpayIpn(ipnParams).get("RspCode")).isEqualTo("00");

        service.fulfillOrderLine(merchantOwner, order.id(), lineId);
        assertThatThrownBy(() -> service.fulfillOrderLine(merchantOwner, order.id(), lineId))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("ORDER_INVALID_STATE");

        assertThatThrownBy(() -> service.createOrderReturnRequest(
                "buyer-return-1",
                order.id(),
                lineId,
                new CreateOrderReturnRequest("REFUND", 5, "Trả vượt số lượng đã mua")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RETURN_QUANTITY_EXCEEDED");

        OrderReturnResponse createdReturn = service.createOrderReturnRequest(
                "buyer-return-1",
                order.id(),
                lineId,
                new CreateOrderReturnRequest("REFUND", 2, "Ốc vít không vừa ren giá đỡ dàn nóng"));
        assertThat(createdReturn.status()).isEqualTo("REQUESTED");
        assertThat(createdReturn.organizationId()).isEqualTo(CommerceDataInitializer.MERCHANT_1_ID);

        assertThatThrownBy(() -> service.createOrderReturnRequest(
                "buyer-return-1",
                order.id(),
                lineId,
                new CreateOrderReturnRequest("REFUND", 1, "Duplicate return exceeding line qty")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RETURN_QUANTITY_EXCEEDED");

        // Simulate legacy pre-migration row with version = NULL, then backfill and resolve
        jdbcTemplate.execute("ALTER TABLE order_return_requests ALTER COLUMN version SET NULL");
        jdbcTemplate.update("UPDATE order_return_requests SET version = NULL WHERE id = ?", createdReturn.id());
        assertThat(returnRequestRepository.backfillNullVersions()).isEqualTo(1);

        OrderReturnResponse approved = service.resolveOrderReturnRequest(
                merchantOwner,
                order.id(),
                createdReturn.id(),
                new ResolveOrderReturnRequest("APPROVE", "Cửa hàng đồng ý hoàn tiền 100% và nhận lại bộ ốc vít"));
        assertThat(approved.status()).isEqualTo("APPROVED");

        OrderReturnResponse received = service.receiveOrderReturn(
                merchantOwner,
                order.id(),
                createdReturn.id(),
                new ReceiveOrderReturnRequest("RESELLABLE", "Đã nhận lại bộ ốc vít nguyên vẹn"),
                EtagSupport.format(approved.version()));
        assertThat(received.status()).isEqualTo("APPROVED_PENDING_MANUAL_REFUND");

        ProductResponse afterRefund = service.getProduct(CommerceDataInitializer.PRODUCT_WRENCH_SCREW_KIT_ID);
        assertThat(afterRefund.availableQty()).isEqualTo(initialStock);
        assertThatThrownBy(() -> service.resolveOrderReturnRequest(
                merchantOwner,
                order.id(),
                createdReturn.id(),
                new ResolveOrderReturnRequest("APPROVE", "Retry must not restock twice")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RETURN_ALREADY_RESOLVED");
        assertThat(service.getProduct(CommerceDataInitializer.PRODUCT_WRENCH_SCREW_KIT_ID).availableQty())
                .isEqualTo(initialStock);

        OrderResponse updatedOrder = service.getOrderForPortal(personalActor("buyer-return-1"), order.id());
        assertThat(updatedOrder.lines().getFirst().fulfillmentStatus()).isEqualTo("RETURNED");
        assertThatThrownBy(() -> service.fulfillOrderLine(merchantOwner, order.id(), lineId))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("ORDER_INVALID_STATE");
    }

    @Test
    void coalescesDuplicateCartLinesInSortedProductOrderAndGeneratesDistinctTxnRefs() {
        OrderResponse order = service.createOrder(
                "buyer-coalesce-1",
                new CreateOrderRequest(
                        List.of(
                                new OrderLineRequest(CommerceDataInitializer.PRODUCT_WRENCH_SCREW_KIT_ID, 1),
                                new OrderLineRequest(CommerceDataInitializer.PRODUCT_AC_FILTER_ID, 2),
                                new OrderLineRequest(CommerceDataInitializer.PRODUCT_WRENCH_SCREW_KIT_ID, 3)),
                        "99 Pasteur, Q1"));
        assertThat(order.lines()).hasSize(2);
        assertThat(order.lines().get(0).productId()).isEqualTo(CommerceDataInitializer.PRODUCT_AC_FILTER_ID);
        assertThat(order.lines().get(0).quantity()).isEqualTo(2);
        assertThat(order.lines().get(1).productId()).isEqualTo(CommerceDataInitializer.PRODUCT_WRENCH_SCREW_KIT_ID);
        assertThat(order.lines().get(1).quantity()).isEqualTo(4);

        PaymentAttemptResponse attempt1 = service.createPaymentAttempt("buyer-coalesce-1", order.id());
        PaymentAttemptResponse attempt2 = service.createPaymentAttempt("buyer-coalesce-1", order.id());
        assertThat(attempt1.txnRef()).isNotEqualTo(attempt2.txnRef());
    }

    @Test
    void listOrderReturnsEnforcesOwnershipCheck() {
        OrderResponse order = service.createOrder(
                "buyer-owner-xyz",
                new CreateOrderRequest(
                        List.of(new OrderLineRequest(CommerceDataInitializer.PRODUCT_WRENCH_SCREW_KIT_ID, 1)),
                        "123 Nguyễn Huệ, Q1"));

        assertThatThrownBy(() -> service.listOrderReturnsPage(personalActor("stranger-user"), order.id(), 1, 20))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");
        assertThatThrownBy(() -> service.listOrderReturnsPage(
                orgOwnerActor("other-merchant-user", CommerceDataInitializer.MERCHANT_2_ID), order.id(), 1, 20))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");

        assertThat(service.listOrderReturnsPage(personalActor("buyer-owner-xyz"), order.id(), 1, 20).items()).isEmpty();
        assertThat(service.listOrderReturnsPage(adminActor("admin-user"), order.id(), 1, 20).items()).isEmpty();
    }

    @Test
    void rejectsInvalidReturnUrlIpnTamperingAndCrossTenantMerchantSpoofing() {
        OrderResponse order = service.createOrder(
                "buyer-sec-1",
                new CreateOrderRequest(
                        List.of(new OrderLineRequest(CommerceDataInitializer.PRODUCT_AC_FILTER_ID, 1)),
                        "12 Le Loi, Q1"));

        assertThatThrownBy(() -> service.createPaymentAttempt(
                "buyer-sec-1", order.id(), "https://evil.example.com/steal"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");

        PaymentAttemptResponse attempt = service.createPaymentAttempt("buyer-sec-1", order.id());

        Map<String, String> badTmn = new HashMap<>();
        badTmn.put("vnp_TxnRef", attempt.txnRef());
        badTmn.put("vnp_Amount", String.valueOf(attempt.amount() * 100L));
        badTmn.put("vnp_ResponseCode", "00");
        badTmn.put("vnp_TmnCode", "WRONG_TMN");
        badTmn.put("vnp_SecureHash", vnpayStrategy.signParamsForTest(badTmn));
        assertThat(service.handleVnpayIpn(badTmn).get("RspCode")).isEqualTo("97");

        Map<String, String> badAmount = new HashMap<>();
        badAmount.put("vnp_TxnRef", attempt.txnRef());
        badAmount.put("vnp_Amount", "100");
        badAmount.put("vnp_ResponseCode", "00");
        badAmount.put("vnp_TmnCode", "HOMECARE01");
        badAmount.put("vnp_SecureHash", vnpayStrategy.signParamsForTest(badAmount));
        assertThat(service.handleVnpayIpn(badAmount).get("RspCode")).isEqualTo("04");
        assertThat(service.getOrderForPortal(personalActor("buyer-sec-1"), order.id()).status())
                .isEqualTo("AWAITING_PAYMENT");

        // Non-00 IPN fails only the attempt and keeps the order AWAITING_PAYMENT for retry
        Map<String, String> failedIpn = new HashMap<>();
        failedIpn.put("vnp_TxnRef", attempt.txnRef());
        failedIpn.put("vnp_Amount", String.valueOf(attempt.amount() * 100L));
        failedIpn.put("vnp_ResponseCode", "24");
        failedIpn.put("vnp_TmnCode", "HOMECARE01");
        failedIpn.put("vnp_SecureHash", vnpayStrategy.signParamsForTest(failedIpn));
        assertThat(service.handleVnpayIpn(failedIpn).get("RspCode")).isEqualTo("00");
        assertThat(service.getOrderForPortal(personalActor("buyer-sec-1"), order.id()).status())
                .isEqualTo("AWAITING_PAYMENT");

        PaymentAttemptResponse retryAttempt = service.createPaymentAttempt("buyer-sec-1", order.id());
        Map<String, String> retrySuccessIpn = new HashMap<>();
        retrySuccessIpn.put("vnp_TxnRef", retryAttempt.txnRef());
        retrySuccessIpn.put("vnp_Amount", String.valueOf(retryAttempt.amount() * 100L));
        retrySuccessIpn.put("vnp_ResponseCode", "00");
        retrySuccessIpn.put("vnp_TmnCode", "HOMECARE01");
        retrySuccessIpn.put("vnp_SecureHash", vnpayStrategy.signParamsForTest(retrySuccessIpn));
        assertThat(service.handleVnpayIpn(retrySuccessIpn).get("RspCode")).isEqualTo("00");
        assertThat(service.getOrderForPortal(personalActor("buyer-sec-1"), order.id()).status())
                .isEqualTo("CONFIRMED");

        ActorContext unknownOrgActor = orgOwnerActor("stranger-org-user", UUID.randomUUID());
        assertThatThrownBy(() -> service.ordersPage(unknownOrgActor, null, null, null, 1, 20))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");

        ActorContext techWithoutReadPerm = new ActorContext(
                "tech-user",
                AccessMode.ORGANIZATION,
                CommerceDataInitializer.MERCHANT_1_ID,
                Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(),
                Set.of(RbacConstants.ORG_ROLE_TECHNICIAN),
                OrgRolePermissionMapper.permissionsFor(RbacConstants.ORG_ROLE_TECHNICIAN));
        assertThatThrownBy(() -> service.ordersPage(techWithoutReadPerm, null, null, null, 1, 20))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");

        ActorContext otherMerchantActor = orgOwnerActor("other-org-user", CommerceDataInitializer.MERCHANT_2_ID);
        assertThatThrownBy(() -> service.fulfillOrderLine(
                otherMerchantActor,
                order.id(),
                order.lines().getFirst().id()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");

        assertThatThrownBy(() -> service.fulfillOrderLine(
                personalActor("stranger-org-user"),
                order.id(),
                order.lines().getFirst().id()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");

        assertThatThrownBy(() -> service.fulfillOrderLine(
                techWithoutReadPerm,
                order.id(),
                order.lines().getFirst().id()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");
    }

    @Test
    void installationCheckoutEnforcesQtyOneAffiliationConsentAndIndependentDeclineRefund() {
        UUID installOfferingId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID addrId = UUID.randomUUID();
        UUID installableProductId = UUID.randomUUID();
        productRepository.saveAndFlush(ProductEntity.builder()
                .id(installableProductId)
                .merchantId(CommerceDataInitializer.MERCHANT_1_ID)
                .sku("INSTALL-AC-" + UUID.randomUUID().toString().substring(0, 6))
                .name("Máy lạnh Inverter 1.5HP")
                .category("AC")
                .brand("Daikin")
                .productType("LARGE_APPLIANCE")
                .unitPrice(9_500_000L)
                .warrantyMonths(24)
                .returnWindowDays(7)
                .installable(true)
                .defaultInstallCategory("AC_REPAIR_INSTALL")
                .status(EntityStatus.ACTIVE.name())
                .createdAt(Instant.now())
                .build());
        inventoryRepository.saveAndFlush(InventoryEntity.builder()
                .id(UUID.randomUUID())
                .productId(installableProductId)
                .availableQty(10)
                .reservedQty(0)
                .updatedAt(Instant.now())
                .build());

        when(householdAddressClient.resolveUserAddress(addrId, "buyer-install-1"))
                .thenReturn(new HouseholdAddressClient.ResolvedShippingAddress(
                        addrId, "Minh", "0901234567", "10 Lê Lợi", "001", "P1", "79", "HCM",
                        "10 Lê Lợi, P1, HCM", 10.7, 106.6));
        when(providerOfferingClient.verify(installOfferingId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(installOfferingId.toString())
                        .setProviderId(providerId.toString())
                        .setName("Lắp đặt máy lạnh chuẩn")
                        .setCategory("AC_REPAIR_INSTALL")
                        .setBasePrice(350_000L)
                        .setActive(true)
                        .build());

        // 1. Missing consent rejected (D-01)
        when(providerOfferingClient.isInstallProviderAffiliated(CommerceDataInitializer.MERCHANT_1_ID, providerId))
                .thenReturn(true);
        assertThatThrownBy(() -> service.createOrder(
                "buyer-install-1",
                new CreateOrderRequest(
                        List.of(new OrderLineRequest(installableProductId, 1)),
                        "10 Lê Lợi", addrId, installOfferingId, addrId, null, providerId, false, "v0.2-d01", null)))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("consent");

        // 2. Qty > 1 rejected (2026-12-05 scope limit)
        assertThatThrownBy(() -> service.createOrder(
                "buyer-install-1",
                CreateOrderRequest.builder()
                        .items(List.of(new OrderLineRequest(installableProductId, 2)))
                        .shippingAddress("10 Lê Lợi")
                        .shippingAddressId(addrId)
                        .installOfferingId(installOfferingId)
                        .serviceAddressId(addrId)
                        .installProviderId(providerId)
                        .installConsentAccepted(true)
                        .installConsentVersion("v0.2-d01")
                        .build()))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("quantity 1");

        // 3. Unaffiliated provider rejected (D-01)
        when(providerOfferingClient.isInstallProviderAffiliated(CommerceDataInitializer.MERCHANT_1_ID, providerId))
                .thenReturn(false);
        assertThatThrownBy(() -> service.createOrder(
                "buyer-install-1",
                CreateOrderRequest.builder()
                        .items(List.of(new OrderLineRequest(installableProductId, 1)))
                        .shippingAddress("10 Lê Lợi")
                        .shippingAddressId(addrId)
                        .installOfferingId(installOfferingId)
                        .serviceAddressId(addrId)
                        .installProviderId(providerId)
                        .installConsentAccepted(true)
                        .installConsentVersion("v0.2-d01")
                        .build()))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("affiliated");

        // 4. Valid qty=1 + affiliated provider + buyer consent -> succeeds, snapshots provider & consent,
        //    and declining replacement resolves ONLY installation refund while keeping product order CONFIRMED.
        when(providerOfferingClient.isInstallProviderAffiliated(CommerceDataInitializer.MERCHANT_1_ID, providerId))
                .thenReturn(true);
        OrderResponse order = service.createOrder(
                "buyer-install-1",
                CreateOrderRequest.builder()
                        .items(List.of(new OrderLineRequest(installableProductId, 1)))
                        .shippingAddress("10 Lê Lợi")
                        .shippingAddressId(addrId)
                        .installOfferingId(installOfferingId)
                        .serviceAddressId(addrId)
                        .installProviderId(providerId)
                        .installConsentAccepted(true)
                        .installConsentVersion("v0.2-d01")
                        .build());
        payOrderViaVnpay("buyer-install-1", order.id());

        UUID lineId = order.lines().getFirst().id();
        assertThat(outboxEventRepository.findAll().stream()
                .noneMatch(e -> order.id().equals(e.getAggregateId())
                        && "ORDER_INSTALLATION_REQUESTED".equals(e.getEventType())))
                .isTrue();
        var installSnap = componentSnapshotRepository.findByOrderLineIdAndComponentType(lineId, "INSTALLATION")
                .orElseThrow();
        assertThat(installSnap.isProductReady()).isFalse();
        assertThat(installSnap.getEntitlementStatus()).isEqualTo("ACTIVE");
        assertThat(installSnap.getProviderId()).isEqualTo(providerId);
        assertThat(installSnap.isProviderConsentAccepted()).isTrue();
        assertThat(installSnap.getRefundableRemainingAmount()).isEqualTo(350_000L);

        service.fulfillOrderLine(adminActor("admin-1"), order.id(), lineId);
        var readySnap = componentSnapshotRepository.findByOrderLineIdAndComponentType(lineId, "INSTALLATION")
                .orElseThrow();
        assertThat(readySnap.isProductReady()).isTrue();

        OrderResponse afterDecline = service.respondInstallationProviderConsent(
                "buyer-install-1",
                order.id(),
                new UpdateInstallationConsentRequest(null, null, false, "v0.2-d01"));
        assertThat(afterDecline.status()).isEqualTo("DELIVERED");
        assertThat(installationRefundRepository.findAll().stream()
                .anyMatch(r -> r.getOrderLineId().equals(lineId) && r.getAmount() == 350_000L))
                .isTrue();

        // 5. Claim/Release/Lifecycle guards + zero-price included installation (REV-01/07/08)
        UUID freeOfferingId = UUID.randomUUID();
        when(householdAddressClient.resolveUserAddress(addrId, "buyer-install-2"))
                .thenReturn(new HouseholdAddressClient.ResolvedShippingAddress(
                        addrId, "Minh 2", "0901234568", "10 Lê Lợi", "001", "P1", "79", "HCM",
                        "10 Lê Lợi, P1, HCM", 10.7, 106.6));
        when(providerOfferingClient.verify(freeOfferingId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(freeOfferingId.toString())
                        .setActive(true)
                        .setCoverageChecked(true)
                        .setCoverageMatched(true)
                        .setProviderId(providerId.toString())
                        .setName("Lắp đặt miễn phí kèm máy")
                        .setCategory("AC_REPAIR_INSTALL")
                        .setBasePrice(0L)
                        .build());
        OrderResponse zeroOrder = service.createOrder(
                "buyer-install-2",
                CreateOrderRequest.builder()
                        .items(List.of(new OrderLineRequest(installableProductId, 1)))
                        .shippingAddress("10 Lê Lợi")
                        .shippingAddressId(addrId)
                        .installOfferingId(freeOfferingId)
                        .serviceAddressId(addrId)
                        .installProviderId(providerId)
                        .installConsentAccepted(true)
                        .installConsentVersion("v0.2-d01")
                        .build());
        payOrderViaVnpay("buyer-install-2", zeroOrder.id());
        UUID zeroLineId = zeroOrder.lines().getFirst().id();
        UUID booking1 = UUID.randomUUID();

        // Before delivery -> claim fails
        var beforeDeliveryClaim = service.claimInstallationEntitlement(
                zeroLineId, "buyer-install-2", booking1, providerId, freeOfferingId);
        assertThat(beforeDeliveryClaim.claimed()).isFalse();
        assertThat(beforeDeliveryClaim.reason()).contains("delivered");

        // After delivery -> claim succeeds (even with 0 VND fee), duplicate fails, release restores ACTIVE
        service.fulfillOrderLine(adminActor("admin-1"), zeroOrder.id(), zeroLineId);
        var firstClaim = service.claimInstallationEntitlement(
                zeroLineId, "buyer-install-2", booking1, providerId, freeOfferingId);
        assertThat(firstClaim.claimed()).isTrue();
        assertThat(firstClaim.installAmount()).isZero();
        assertThat(service.claimInstallationEntitlement(
                zeroLineId, "buyer-install-2", UUID.randomUUID(), providerId, freeOfferingId).claimed())
                .isFalse();
        assertThat(service.releaseInstallationEntitlement(zeroLineId, booking1, "CUSTOMER_CANCELLED").updated())
                .isTrue();

        var delayed = new InstallationCompletionConsumer(service, new ObjectMapper());
        String stale = """
                {"eventType":"INSTALLATION_COMPLETED","data":{"bookingId":"%s","orderLineId":"%s"}}
                """.formatted(booking1, zeroLineId);
        assertThatThrownBy(() -> delayed.onDomainEvent(stale)).isInstanceOf(IllegalStateException.class);
        assertThat(componentSnapshotRepository.findByOrderLineIdAndComponentType(zeroLineId, "INSTALLATION")
                .orElseThrow().getEntitlementStatus()).isEqualTo("ACTIVE");

        // Rebook -> start work -> blocks declining consent
        UUID booking2 = UUID.randomUUID();
        assertThat(service.claimInstallationEntitlement(
                zeroLineId, "buyer-install-2", booking2, providerId, freeOfferingId).claimed())
                .isTrue();
        assertThatThrownBy(() -> delayed.onDomainEvent(stale)).isInstanceOf(IllegalStateException.class);
        assertThat(componentSnapshotRepository.findByOrderLineIdAndComponentType(zeroLineId, "INSTALLATION")
                .orElseThrow().getInstallationBookingId()).isEqualTo(booking2);
        assertThat(service.markInstallationLifecycle(
                zeroLineId, booking2, "SERVICE_STARTED", "STARTED").updated())
                .isTrue();
        assertThatThrownBy(() -> service.respondInstallationProviderConsent(
                "buyer-install-2", zeroOrder.id(), new UpdateInstallationConsentRequest(null, null, false, "v0.2")))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("started or completed");
        var consumer = new InstallationCompletionConsumer(service, new ObjectMapper());
        String completed = """
                {"eventType":"INSTALLATION_COMPLETED","data":{"bookingId":"%s","orderLineId":"%s"}}
                """.formatted(booking2, zeroLineId);
        assertThatThrownBy(() -> consumer.onDomainEvent(completed.replace(booking2.toString(), UUID.randomUUID().toString())))
                .isInstanceOf(IllegalStateException.class);
        consumer.onDomainEvent(completed);
        consumer.onDomainEvent(completed);
        assertThat(componentSnapshotRepository.findByOrderLineIdAndComponentType(zeroLineId, "INSTALLATION")
                .orElseThrow().getEntitlementStatus()).isEqualTo("SERVICE_COMPLETED");
        assertThat(service.markInstallationLifecycle(
                zeroLineId, booking2, "SERVICE_COMPLETED", "ACCEPTED").entitlementStatus())
                .isEqualTo("SERVICE_COMPLETED");
    }

    @Test
    void partialReturnAllowsRemainingUnitDeliveryAndPropagatesUnitKeys() throws Exception {
        UUID addrId = UUID.randomUUID();
        when(householdAddressClient.resolveUserAddress(addrId, "buyer-partial-ret"))
                .thenReturn(new HouseholdAddressClient.ResolvedShippingAddress(
                        addrId, "Lan", "0901239999", "12 Nguyễn Trãi", "001", "P1", "79", "HCM",
                        "12 Nguyễn Trãi, P1, HCM", 10.7, 106.6));

        UUID productId = UUID.randomUUID();
        productRepository.saveAndFlush(ProductEntity.builder()
                .id(productId)
                .merchantId(CommerceDataInitializer.MERCHANT_1_ID)
                .sku("SKU-PARTIAL-3")
                .name("Van khóa thông minh")
                .category("OTHER")
                .brand("HomeCare")
                .productType("SMALL_PART")
                .unitPrice(200_000L)
                .warrantyMonths(12)
                .returnWindowDays(15)
                .status(EntityStatus.ACTIVE.name())
                .createdAt(Instant.now())
                .build());
        inventoryRepository.saveAndFlush(InventoryEntity.builder()
                .id(UUID.randomUUID())
                .productId(productId)
                .availableQty(10)
                .reservedQty(0)
                .updatedAt(Instant.now())
                .build());

        OrderResponse order = service.createOrder(
                "buyer-partial-ret",
                CreateOrderRequest.builder()
                        .items(List.of(new OrderLineRequest(productId, 3)))
                        .shippingAddress("12 Nguyễn Trãi")
                        .shippingAddressId(addrId)
                        .build());
        payOrderViaVnpay("buyer-partial-ret", order.id());
        UUID lineId = order.lines().getFirst().id();

        ActorContext admin = new ActorContext(
                "admin-1", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_ADMIN), Set.of(), Set.of(), Set.of());

        // Deliver 2 units (:1, :2)
        OrderResponse partial = service.fulfillOrderLine(
                admin, order.id(), lineId,
                new FulfillOrderLineRequest(2, List.of(lineId + ":1", lineId + ":2")));
        assertThat(partial.lines().getFirst().fulfillmentStatus()).isEqualTo("PARTIALLY_DELIVERED");

        // Buyer returns exact unit :2 -> approve -> line stays PARTIALLY_RETURNED (NOT RETURNED)
        var ret = service.createOrderReturnRequest(
                "buyer-partial-ret", order.id(), lineId,
                new CreateOrderReturnRequest("REFUND", 1, "Hỏng chiếc #2", List.of(lineId + ":2")));
        assertThat(ret.unitKeys()).containsExactly(lineId + ":2");
        assertThatThrownBy(() -> service.createOrderReturnRequest(
                "buyer-partial-ret", order.id(), lineId,
                new CreateOrderReturnRequest("REFUND", 1, "Trùng unitKey", List.of(lineId + ":2"))))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RETURN_QUANTITY_EXCEEDED");
        var resolved = service.resolveOrderReturnRequest(
                admin, order.id(), ret.id(), new ResolveOrderReturnRequest("APPROVE", "OK"),
                EtagSupport.format(ret.version()));
        assertThat(resolved.status()).isEqualTo("APPROVED");
        var received = service.receiveOrderReturn(
                admin, order.id(), ret.id(), new ReceiveOrderReturnRequest("RESELLABLE", "Received #2"),
                EtagSupport.format(resolved.version()));
        assertThat(received.status()).isEqualTo("APPROVED_PENDING_MANUAL_REFUND");
        assertThat(service.getOrderForPortal(personalActor("buyer-partial-ret"), order.id())
                .lines().getFirst().fulfillmentStatus()).isEqualTo("PARTIALLY_RETURNED");

        // Remaining 3rd unit can still be fulfilled after partial return approval!
        OrderResponse after3rdDelivery = service.fulfillOrderLine(
                admin, order.id(), lineId,
                new FulfillOrderLineRequest(1, List.of(lineId + ":3")));
        assertThat(after3rdDelivery.lines().getFirst().deliveredQuantity()).isEqualTo(3);

        var refreshed = returnRequestRepository.findById(ret.id()).orElseThrow();
        service.confirmManualRefund(
                admin, order.id(), ret.id(),
                new ConfirmManualRefundRequest("REF-PARTIAL-1", "Done"),
                EtagSupport.format(refreshed.getVersion()));

        var refundEvent = outboxEventRepository.findAll().stream()
                .filter(e -> order.id().equals(e.getAggregateId())
                        && "order.refund.succeeded.v1".equals(e.getEventType()))
                .findFirst()
                .orElseThrow();
        assertThat(refundEvent.getPayloadJson()).contains("unitKeys");
        assertThat(refundEvent.getPayloadJson()).contains(lineId + ":2");
    }

    @Test
    void multiDeviceCartWithSameSkuValidatesEachDeviceAndPresistsSeparateOrderLines() {
        UUID addrId = UUID.randomUUID();
        when(householdAddressClient.resolveUserAddress(addrId, "buyer-multi-dev"))
                .thenReturn(new HouseholdAddressClient.ResolvedShippingAddress(
                        addrId, "Minh", "0901237777", "15 Hai Bà Trưng", "001", "P1", "79", "HCM",
                        "15 Hai Bà Trưng, P1, HCM", 10.7, 106.6));

        UUID deviceA = UUID.randomUUID();
        UUID deviceB = UUID.randomUUID();
        when(householdAddressClient.verifyDevice(deviceA, "buyer-multi-dev"))
                .thenReturn(new HouseholdAddressClient.ResolvedDevice(deviceA, "AC", "Daikin", "FTKF25"));
        when(householdAddressClient.verifyDevice(deviceB, "buyer-multi-dev"))
                .thenReturn(new HouseholdAddressClient.ResolvedDevice(deviceB, "AC", "LG", "V10API"));

        UUID partId = UUID.randomUUID();
        productRepository.saveAndFlush(ProductEntity.builder()
                .id(partId)
                .merchantId(CommerceDataInitializer.MERCHANT_1_ID)
                .sku("SKU-SHARED-FILTER")
                .name("Lưới lọc bụi điều hòa")
                .category("OTHER")
                .brand("Universal")
                .productType("SMALL_PART")
                .unitPrice(120_000L)
                .warrantyMonths(3)
                .returnWindowDays(7)
                .status(EntityStatus.ACTIVE.name())
                .createdAt(Instant.now())
                .build());
        inventoryRepository.saveAndFlush(InventoryEntity.builder()
                .id(UUID.randomUUID())
                .productId(partId)
                .availableQty(5)
                .reservedQty(0)
                .updatedAt(Instant.now())
                .build());

        // Second item shares partId but points to deviceB without UNKNOWN ack -> must be rejected!
        assertThatThrownBy(() -> service.createOrder(
                "buyer-multi-dev",
                CreateOrderRequest.builder()
                        .items(List.of(
                                new OrderLineRequest(partId, 1, deviceA, null, true),
                                new OrderLineRequest(partId, 1, deviceB, null, false)))
                        .shippingAddress("15 Hai Bà Trưng")
                        .shippingAddressId(addrId)
                        .build()))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("acknowledgement");

        // When both items are acknowledged -> both targetDeviceId rows are persisted distinctly!
        OrderResponse order = service.createOrder(
                "buyer-multi-dev",
                CreateOrderRequest.builder()
                        .items(List.of(
                                new OrderLineRequest(partId, 1, deviceA, null, true),
                                new OrderLineRequest(partId, 1, deviceB, null, true)))
                        .shippingAddress("15 Hai Bà Trưng")
                        .shippingAddressId(addrId)
                        .build());
        assertThat(order.lines()).hasSize(2);
        assertThat(order.lines()).extracting(l -> l.targetDeviceId())
                .containsExactlyInAnyOrder(deviceA, deviceB);

        // Verify claimPartsOrderLine enforces ownership, delivery, device matching & cumulative qty (REV-06)
        payOrderViaVnpay("buyer-multi-dev", order.id());
        UUID lineA = order.lines().stream().filter(l -> deviceA.equals(l.targetDeviceId())).findFirst().orElseThrow().id();
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(lineA).customerProfileId("buyer-multi-dev").targetDeviceId(deviceA)
                .quantity(1).bookingId(UUID.randomUUID()).build()).claimed()).isFalse();
        service.fulfillOrderLine(adminActor("admin-1"), order.id(), lineA);
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(lineA).customerProfileId("other-buyer").targetDeviceId(deviceA)
                .quantity(1).bookingId(UUID.randomUUID()).build()).claimed()).isFalse();
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(lineA).customerProfileId("buyer-multi-dev").targetDeviceId(deviceB)
                .quantity(1).bookingId(UUID.randomUUID()).build()).claimed()).isFalse();
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(lineA).customerProfileId("buyer-multi-dev").targetDeviceId(deviceA)
                .quantity(1).bookingId(UUID.randomUUID()).build()).claimed()).isTrue();
        // Second claim exceeds delivered unconsumed quantity
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(lineA).customerProfileId("buyer-multi-dev").targetDeviceId(deviceA)
                .quantity(1).bookingId(UUID.randomUUID()).build()).claimed()).isFalse();
    }

    @Test
    void mixedCartSmallPartBeforeInstallableSkuWithInstallationSucceedsAndExposesOrderInstallMetadata() {
        UUID smallPartId = UUID.fromString("00000000-0000-0000-0000-000000000010");
        UUID installableId = UUID.fromString("ffffffff-ffff-ffff-ffff-fffffffffff1");
        UUID addrId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID offeringId = UUID.randomUUID();

        productRepository.saveAndFlush(ProductEntity.builder()
                .id(smallPartId)
                .merchantId(CommerceDataInitializer.MERCHANT_1_ID)
                .sku("SKU-MIXED-PART")
                .name("Ống đồng")
                .category("OTHER")
                .brand("HomeCare")
                .productType("SMALL_PART")
                .unitPrice(100_000L)
                .warrantyMonths(3)
                .returnWindowDays(7)
                .status(EntityStatus.ACTIVE.name())
                .createdAt(Instant.now())
                .build());
        inventoryRepository.saveAndFlush(InventoryEntity.builder()
                .id(UUID.randomUUID())
                .productId(smallPartId)
                .availableQty(5)
                .reservedQty(0)
                .updatedAt(Instant.now())
                .build());
        productRepository.saveAndFlush(ProductEntity.builder()
                .id(installableId)
                .merchantId(CommerceDataInitializer.MERCHANT_1_ID)
                .sku("SKU-MIXED-AC")
                .name("Máy lạnh Mixed")
                .category("AC")
                .brand("Daikin")
                .productType("LARGE_APPLIANCE")
                .unitPrice(8_000_000L)
                .warrantyMonths(24)
                .returnWindowDays(7)
                .installable(true)
                .defaultInstallCategory("AC_REPAIR_INSTALL")
                .status(EntityStatus.ACTIVE.name())
                .createdAt(Instant.now())
                .build());
        inventoryRepository.saveAndFlush(InventoryEntity.builder()
                .id(UUID.randomUUID())
                .productId(installableId)
                .availableQty(5)
                .reservedQty(0)
                .updatedAt(Instant.now())
                .build());

        when(householdAddressClient.resolveUserAddress(addrId, "buyer-mixed"))
                .thenReturn(new HouseholdAddressClient.ResolvedShippingAddress(
                        addrId, "An", "0901112233", "18 Võ Văn Tần", "001", "P1", "79", "HCM",
                        "18 Võ Văn Tần, P1, HCM", 10.7, 106.6));
        when(providerOfferingClient.verify(offeringId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(offeringId.toString())
                        .setProviderId(providerId.toString())
                        .setName("Lắp đặt trọn gói")
                        .setCategory("AC_REPAIR_INSTALL")
                        .setBasePrice(400_000L)
                        .setActive(true)
                        .build());
        when(providerOfferingClient.isInstallProviderAffiliated(CommerceDataInitializer.MERCHANT_1_ID, providerId))
                .thenReturn(true);

        OrderResponse order = service.createOrder(
                "buyer-mixed",
                CreateOrderRequest.builder()
                        .items(List.of(
                                new OrderLineRequest(smallPartId, 2),
                                new OrderLineRequest(installableId, 1)))
                        .shippingAddress("18 Võ Văn Tần")
                        .shippingAddressId(addrId)
                        .installOfferingId(offeringId)
                        .serviceAddressId(addrId)
                        .installProviderId(providerId)
                        .installConsentAccepted(true)
                        .installConsentVersion("v0.2-d01")
                        .build());
        payOrderViaVnpay("buyer-mixed", order.id());

        OrderResponse fetched = service.getOrderForPortal(personalActor("buyer-mixed"), order.id());
        assertThat(fetched.installOfferingId()).isEqualTo(offeringId);
        assertThat(fetched.installProviderId()).isEqualTo(providerId);
        assertThat(fetched.installAmount()).isEqualTo(400_000L);
        assertThat(fetched.installConsentAccepted()).isTrue();
        assertThat(fetched.installProductReady()).isFalse();
        assertThat(fetched.installEntitlementStatus()).isEqualTo("ACTIVE");

        UUID installLineId = fetched.lines().stream()
                .filter(l -> installableId.equals(l.productId())).findFirst().orElseThrow().id();
        service.fulfillOrderLine(adminActor("admin-1"), order.id(), installLineId);
        OrderResponse afterDeliver = service.getOrderForPortal(personalActor("buyer-mixed"), order.id());
        assertThat(afterDeliver.installProductReady()).isTrue();
        assertThat(afterDeliver.installOrderLineId()).isEqualTo(installLineId);
    }

    @Test
    void claimPartsIsIdempotentReleasableAndEnforcesProductDeviceAndReturnConsistency() {
        UUID addrId = UUID.randomUUID();
        when(householdAddressClient.resolveUserAddress(addrId, "buyer-parts-idem"))
                .thenReturn(new HouseholdAddressClient.ResolvedShippingAddress(
                        addrId, "Bình", "0902223344", "20 Nguyễn Trãi", "001", "P1", "79", "HCM",
                        "20 Nguyễn Trãi, P1, HCM", 10.7, 106.6));
        UUID dev1 = UUID.randomUUID();
        UUID dev2 = UUID.randomUUID();
        when(householdAddressClient.verifyDevice(dev1, "buyer-parts-idem"))
                .thenReturn(new HouseholdAddressClient.ResolvedDevice(dev1, "AC", "Daikin", "FTKF25"));

        ProductEntity part = productRepository.saveAndFlush(ProductEntity.builder()
                .id(UUID.randomUUID())
                .merchantId(CommerceDataInitializer.MERCHANT_1_ID)
                .sku("SKU-PART-IDEM")
                .name("Tụ điện 35uF")
                .category("AC")
                .brand("Daikin")
                .productType("SMALL_PART")
                .unitPrice(120_000L)
                .warrantyMonths(3)
                .returnWindowDays(7)
                .installable(false)
                .status(EntityStatus.ACTIVE.name())
                .createdAt(Instant.now())
                .build());
        inventoryRepository.saveAndFlush(InventoryEntity.builder()
                .id(UUID.randomUUID()).productId(part.getId()).availableQty(10).reservedQty(0).updatedAt(Instant.now()).build());

        ProductEntity appliance = productRepository.saveAndFlush(ProductEntity.builder()
                .id(UUID.randomUUID())
                .merchantId(CommerceDataInitializer.MERCHANT_1_ID)
                .sku("SKU-APP-NOCLAIM")
                .name("Máy lạnh Nguyên Chiếc")
                .category("AC")
                .brand("Daikin")
                .productType("LARGE_APPLIANCE")
                .unitPrice(7_000_000L)
                .warrantyMonths(12)
                .returnWindowDays(7)
                .installable(true)
                .defaultInstallCategory("AC_REPAIR_INSTALL")
                .status(EntityStatus.ACTIVE.name())
                .createdAt(Instant.now())
                .build());
        inventoryRepository.saveAndFlush(InventoryEntity.builder()
                .id(UUID.randomUUID()).productId(appliance.getId()).availableQty(10).reservedQty(0).updatedAt(Instant.now()).build());

        OrderResponse order = service.createOrder(
                "buyer-parts-idem",
                CreateOrderRequest.builder()
                        .items(List.of(
                                new OrderLineRequest(part.getId(), 2, dev1, null, true),
                                new OrderLineRequest(appliance.getId(), 2)))
                        .shippingAddress("20 Nguyễn Trãi")
                        .shippingAddressId(addrId)
                        .build());
        payOrderViaVnpay("buyer-parts-idem", order.id());
        UUID partLineId = order.lines().stream().filter(l -> part.getId().equals(l.productId())).findFirst().orElseThrow().id();
        UUID appLineId = order.lines().stream().filter(l -> appliance.getId().equals(l.productId())).findFirst().orElseThrow().id();
        service.fulfillOrderLine(adminActor("admin-1"), order.id(), partLineId);
        service.fulfillOrderLine(adminActor("admin-1"), order.id(), appLineId);

        UUID bookingId = UUID.randomUUID();
        // Whole appliance cannot be claimed as a spare part
        var applianceClaim = service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(appLineId).customerProfileId("buyer-parts-idem")
                .quantity(1).bookingId(bookingId).claimOperationId("op-app-1").build());
        assertThat(applianceClaim.claimed()).isFalse();

        // Target device mismatch or missing targetDeviceId on device-bound line rejected
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev2)
                .quantity(1).bookingId(bookingId).claimOperationId("op-dev-mismatch").build()).claimed()).isFalse();
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem")
                .quantity(1).bookingId(bookingId).claimOperationId("op-dev-null").build()).claimed()).isFalse();
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("op-prod-mismatch")
                .expectedProductId(UUID.randomUUID()).build()).claimed()).isFalse();

        // Idempotent replay with same claimOperationId does not double-consume
        var first = service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-1").expectedProductId(part.getId()).build());
        var replay = service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-1").expectedProductId(part.getId()).build());
        assertThat(first.claimed()).isTrue();
        assertThat(replay.claimed()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);

        // Distinct operationId within same booking consumes second unit independently
        var second = service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-2").expectedProductId(part.getId()).build());
        assertThat(second.claimed()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        // Cannot request return when all units are already consumed as parts
        assertThatThrownBy(() -> service.createOrderReturnRequest(
                "buyer-parts-idem", "Bình", order.id(), partLineId,
                new CreateOrderReturnRequest("REFUND", 1, "Đã dùng hết", List.of(partLineId + ":1"))))
                .isInstanceOf(DomainException.class);

        // Releasing one claim restores partsConsumedQty, fences stale attempts, and allows valid logical retries
        var released = service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId("pu-op-2").reason("BOOKING_TX_FAILED").build());
        assertThat(released.released()).isTrue();
        assertThat(released.outcome()).isEqualTo(CommerceDomainService.ReleaseOutcome.RELEASED);
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);

        var reclaimed = service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-2")
                .expectedProductId(part.getId()).attemptToken("att-retry-2").build());
        assertThat(reclaimed.claimed()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        // Stale compensation from an older attempt must not undo the newer attempt's claim
        var staleRelease = service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId("pu-op-2")
                .reason("BOOKING_TX_FAILED").expectedAttemptToken("att-stale-1").build());
        assertThat(staleRelease.released()).isFalse();
        assertThat(staleRelease.outcome()).isEqualTo(CommerceDomainService.ReleaseOutcome.STALE_ATTEMPT);
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        // Conflicting claimOperationId parameters remain rejected
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev2)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-2").build())
                .claimed()).isFalse();

        // Release pu-op-2 cleanly with matching attemptToken for subsequent assertions
        var matchingRelease = service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId("pu-op-2")
                .reason("BOOKING_TX_FAILED").expectedAttemptToken("att-retry-2").build());
        assertThat(matchingRelease.released()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);

        // Out-of-order late older attempt A must NOT overwrite/release newer committed attempt B
        String orderedA = "v1:0000000000000001-aaaaaaaaaaaa";
        String orderedB = "v1:0000000000000002-bbbbbbbbbbbb";
        String orderedC = "v1:0000000000000003-cccccccccccc";
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-ooo")
                .expectedProductId(part.getId()).attemptToken(orderedB).build()).claimed()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        // Delayed request A (and delayed tokenless request) arriving after B is rejected and keeps B's fence intact
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-ooo")
                .expectedProductId(part.getId()).attemptToken(orderedA).build()).claimed()).isFalse();
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-ooo")
                .expectedProductId(part.getId()).build()).claimed()).isFalse();

        // Compensation for A arriving afterward is still rejected as STALE_ATTEMPT; qty stays 2
        var staleOooRelease = service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId("pu-op-ooo")
                .reason("BOOKING_TX_FAILED").expectedAttemptToken(orderedA).build());
        assertThat(staleOooRelease.released()).isFalse();
        assertThat(staleOooRelease.outcome()).isEqualTo(CommerceDomainService.ReleaseOutcome.STALE_ATTEMPT);
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        // Legacy tokenless compensation must NOT release a claim already upgraded to v1 attempt token
        var legacyReleaseOnTokenized = service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId("pu-op-ooo")
                .reason("LEGACY_TX_FAILED").build());
        assertThat(legacyReleaseOnTokenized.released()).isFalse();
        assertThat(legacyReleaseOnTokenized.outcome()).isEqualTo(CommerceDomainService.ReleaseOutcome.STALE_ATTEMPT);
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        // Newer attempt C's compensation arriving BEFORE Claim C must NOT return STALE_ATTEMPT (returns OPERATION_NOT_FOUND so recovery retries)
        var pendingNewerRelease = service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId("pu-op-ooo")
                .reason("BOOKING_TX_FAILED").expectedAttemptToken(orderedC).build());
        assertThat(pendingNewerRelease.released()).isFalse();
        assertThat(pendingNewerRelease.outcome()).isEqualTo(CommerceDomainService.ReleaseOutcome.OPERATION_NOT_FOUND);
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        // If B itself releases, neither delayed A nor duplicate B can reactivate; only newer C can
        assertThat(service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId("pu-op-ooo")
                .reason("B_ROLLBACK").expectedAttemptToken(orderedB).build()).released()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-ooo")
                .expectedProductId(part.getId()).attemptToken(orderedA).build()).claimed()).isFalse();
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-ooo")
                .expectedProductId(part.getId()).attemptToken(orderedB).build()).claimed()).isFalse();
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-ooo")
                .expectedProductId(part.getId()).attemptToken(orderedC).build()).claimed()).isTrue();
        assertThat(service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId("pu-op-ooo")
                .reason("CLEANUP").expectedAttemptToken(orderedC).build()).released()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);

        // Legacy tokenless request + tokenless release remains compatible for rolling upgrades
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-legacy")
                .expectedProductId(part.getId()).build()).claimed()).isTrue();
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-legacy")
                .expectedProductId(part.getId()).build()).claimed()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);
        assertThat(service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId("pu-op-legacy").reason("LEGACY_TX_FAILED").build())
                .released()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);

        // Mixed-generation invariants between legacy UUID tokens and versioned v1 tokens:
        // 1) Legacy UUID claim + v1 early compensation -> OPERATION_NOT_FOUND (recoverable); matching UUID release works
        String legacyUuid1 = UUID.randomUUID().toString();
        String mixedV1 = "v1:0000000000000010-111111111111";
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-mixed")
                .expectedProductId(part.getId()).attemptToken(legacyUuid1).build()).claimed()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        var v1CompBeforeV1Claim = service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId("pu-op-mixed")
                .reason("BOOKING_TX_FAILED").expectedAttemptToken(mixedV1).build());
        assertThat(v1CompBeforeV1Claim.released()).isFalse();
        assertThat(v1CompBeforeV1Claim.outcome()).isEqualTo(CommerceDomainService.ReleaseOutcome.OPERATION_NOT_FOUND);
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        // 2) v1 claim upgrades legacy UUID operation; delayed legacy UUID claim or compensation cannot touch v1 claim
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-mixed")
                .expectedProductId(part.getId()).attemptToken(mixedV1).build()).claimed()).isTrue();
        assertThat(partsClaimOperationRepository.findById("pu-op-mixed").orElseThrow().getLastAttemptToken())
                .isEqualTo(mixedV1);

        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-mixed")
                .expectedProductId(part.getId()).attemptToken(legacyUuid1).build()).claimed()).isFalse();
        var legacyCompAgainstV1 = service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId("pu-op-mixed")
                .reason("LEGACY_TX_FAILED").expectedAttemptToken(legacyUuid1).build());
        assertThat(legacyCompAgainstV1.released()).isFalse();
        assertThat(legacyCompAgainstV1.outcome()).isEqualTo(CommerceDomainService.ReleaseOutcome.STALE_ATTEMPT);
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        // 3) Matching v1 compensation releases; delayed legacy UUID claim cannot reactivate RELEASED v1 op
        var mixedV1Release = service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId("pu-op-mixed")
                .reason("V1_TX_FAILED").expectedAttemptToken(mixedV1).build());
        assertThat(mixedV1Release.released()).isTrue();
        assertThat(mixedV1Release.outcome()).isEqualTo(CommerceDomainService.ReleaseOutcome.RELEASED);
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-mixed")
                .expectedProductId(part.getId()).attemptToken(legacyUuid1).build()).claimed()).isFalse();

        // 4) Genuinely legacy UUID operation still releases when matching its own legacy UUID token
        String legacyUuid2 = UUID.randomUUID().toString();
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("buyer-parts-idem").targetDeviceId(dev1)
                .quantity(1).bookingId(bookingId).claimOperationId("pu-op-legacy-uuid")
                .expectedProductId(part.getId()).attemptToken(legacyUuid2).build()).claimed()).isTrue();
        assertThat(service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId("pu-op-legacy-uuid")
                .reason("LEGACY_TX_FAILED").expectedAttemptToken(legacyUuid2).build()).released()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);

        // Multi-unit warranty/physical partial return requires explicit unitKeys & rejects duplicates
        assertThatThrownBy(() -> service.createOrderReturnRequest(
                "buyer-parts-idem", "Bình", order.id(), appLineId,
                new CreateOrderReturnRequest("REFUND", 1, "Không chọn unit")))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> service.createOrderReturnRequest(
                "buyer-parts-idem", "Bình", order.id(), appLineId,
                new CreateOrderReturnRequest("REFUND", 1, "Trùng unit", List.of(appLineId + ":1", appLineId + ":1"))))
                .isInstanceOf(DomainException.class);
        var exactUnitReturn = service.createOrderReturnRequest(
                "buyer-parts-idem", "Bình", order.id(), appLineId,
                new CreateOrderReturnRequest("REFUND", 1, "Đổi máy #2", List.of(appLineId + ":2")));
        assertThat(exactUnitReturn.unitKeys()).containsExactly(appLineId + ":2");

        // Banned merchant store blocks new orders
        var merchant = merchantRepository.findById(CommerceDataInitializer.MERCHANT_1_ID).orElseThrow();
        String prevStatus = merchant.getStatus();
        merchant.setStatus("BANNED");
        merchantRepository.saveAndFlush(merchant);
        try {
            assertThatThrownBy(() -> service.createOrder(
                    "buyer-parts-idem",
                    CreateOrderRequest.builder()
                            .items(List.of(new OrderLineRequest(part.getId(), 1)))
                            .shippingAddress("20 Nguyễn Trãi")
                            .shippingAddressId(addrId)
                            .build()))
                    .isInstanceOf(DomainException.class);
        } finally {
            merchant.setStatus(prevStatus);
            merchantRepository.saveAndFlush(merchant);
        }
    }

    private static ActorContext adminActor(String userId) {
        return new ActorContext(
                userId,
                AccessMode.PERSONAL,
                null,
                Set.of(RbacConstants.ROLE_ADMIN),
                Set.of(),
                Set.of(),
                Set.of());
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

    @Test
    void recoveryConsumerRejectsMalformedJsonWithoutRetryWhilePreservingTransientRetries() {
        var domainMock = Mockito.mock(CommerceDomainService.class);
        var processedRepoMock = Mockito.mock(CommerceProcessedEventRepository.class);
        var consumer = new CommercePartsClaimRecoveryConsumer(domainMock, processedRepoMock, new ObjectMapper());

        assertThatThrownBy(() -> consumer.onPartsClaimReleaseRetry("{not-valid-json"))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);

        Mockito.when(domainMock.releasePartsOrderLine(Mockito.any()))
                .thenThrow(new RuntimeException("Transient DB connection timeout"));
        String validEventJson = """
                {"eventId":"%s","eventType":"%s","data":{"orderLineId":"%s","claimOperationId":"pu:test"}}
                """.formatted(UUID.randomUUID(), DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY, UUID.randomUUID());

        assertThatThrownBy(() -> consumer.onPartsClaimReleaseRetry(validEventJson))
                .isInstanceOf(IllegalStateException.class);
    }

    private static ActorContext orgOwnerActor(String userId, UUID orgId) {
        return new ActorContext(
                userId,
                AccessMode.ORGANIZATION,
                orgId,
                Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER),
                OrgRolePermissionMapper.permissionsFor(RbacConstants.ORG_ROLE_OWNER));
    }
}
