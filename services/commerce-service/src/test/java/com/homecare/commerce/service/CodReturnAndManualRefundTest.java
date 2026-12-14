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
import com.homecare.commerce.dto.CommerceDtos.OrderLineRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderResponse;
import com.homecare.commerce.dto.CommerceDtos.OrderReturnResponse;
import com.homecare.commerce.dto.CommerceDtos.ReceiveOrderReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.ResolveOrderReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.TakeoverManualRefundRequest;
import com.homecare.grpc.client.MediaInternalClient;
import com.homecare.media.v1.ReserveMediaResponse;
import com.homecare.media.v1.MediaItemSummary;
import org.mockito.Mockito;
import com.homecare.commerce.entity.InventoryEntity;
import com.homecare.commerce.entity.OrderReturnRequestEntity;
import com.homecare.commerce.entity.RefundOperationEntity;
import com.homecare.commerce.repository.CommerceOutboxEventRepository;
import com.homecare.commerce.repository.InventoryRepository;
import com.homecare.commerce.repository.OrderReturnRequestRepository;
import com.homecare.commerce.repository.RefundOperationRepository;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.OrgRolePermissionMapper;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.EtagSupport;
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

@SpringBootTest
@ActiveProfiles("test")
class CodReturnAndManualRefundTest {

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
    private OrderReturnRequestRepository returnRequestRepository;

    @Autowired
    private RefundOperationRepository refundOperationRepository;

    @Autowired
    private CommerceOutboxEventRepository outboxEventRepository;

    @Autowired
    private CommerceMediaAdapter commerceMediaAdapter;

    private boolean originalCodEnabled;
    private boolean originalManualRefundClaimEnabled;

    @BeforeEach
    void setupFlags() {
        originalCodEnabled = appProperties.getCommerce().isCodEnabled();
        originalManualRefundClaimEnabled = appProperties.getCommerce().isManualRefundClaimEnabled();
        appProperties.getCommerce().setCodEnabled(true);
        appProperties.getCommerce().setManualRefundClaimEnabled(false);
    }

    @AfterEach
    void restoreFlags() {
        appProperties.getCommerce().setCodEnabled(originalCodEnabled);
        appProperties.getCommerce().setManualRefundClaimEnabled(originalManualRefundClaimEnabled);
        commerceMediaAdapter.overrideClientForTest(null);
    }

    private static ActorContext orgOwner(String userId, UUID orgId) {
        return new ActorContext(
                userId,
                AccessMode.ORGANIZATION,
                orgId,
                Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER),
                OrgRolePermissionMapper.permissionsFor(RbacConstants.ORG_ROLE_OWNER));
    }

    private OrderResponse createAndDeliverCodOrder(String buyer, int qty) {
        OrderResponse order = service.createOrder(
                buyer,
                "Buyer COD Return",
                CreateOrderRequest.builder()
                        .items(List.of(new OrderLineRequest(CommerceDataInitializer.PRODUCT_AC_FILTER_ID, qty)))
                        .shippingAddress("123 Le Loi")
                        .paymentMethod("COD")
                        .build(),
                "cod-ret-" + UUID.randomUUID());
        ActorContext owner = orgOwner("owner-" + order.merchantId(), order.merchantId());
        service.dispatchCodOrder(owner, order.id());
        return service.deliverAndCollectCodOrder(owner, order.id(), new DeliverCodOrderRequest(order.totalAmount(), "Paid"));
    }

    @Test
    void approveDoesNotRestock_receiveResellableRestocksOnce_andCreatesCodRefundOpWithoutVnpayAttempt() {
        String buyer = "buyer-" + UUID.randomUUID();
        UUID productId = CommerceDataInitializer.PRODUCT_AC_FILTER_ID;
        OrderResponse order = createAndDeliverCodOrder(buyer, 2);
        UUID lineId = order.lines().getFirst().id();
        ActorContext owner = orgOwner("owner-1", order.merchantId());

        InventoryEntity afterDelivery = inventoryRepository.findByProductId(productId).orElseThrow();

        OrderReturnResponse requested = service.createOrderReturnRequest(
                buyer, "Buyer", order.id(), lineId,
                new CreateOrderReturnRequest("REFUND", 1, "Wrong size", List.of(lineId + ":1")));

        // Step 1: APPROVE -> APPROVED, NO restock, NO refund op yet
        OrderReturnResponse approved = service.resolveOrderReturnRequest(
                owner, order.id(), requested.id(),
                new ResolveOrderReturnRequest("APPROVE", "Approved for return"),
                EtagSupport.format(requested.version()));
        assertThat(approved.status()).isEqualTo("APPROVED");
        assertThat(inventoryRepository.findByProductId(productId).orElseThrow().getAvailableQty())
                .isEqualTo(afterDelivery.getAvailableQty());
        assertThat(refundOperationRepository.findByReturnRequestId(requested.id())).isEmpty();

        // Step 2: RECEIVE (RESELLABLE) -> APPROVED_PENDING_MANUAL_REFUND, restocked ONCE, immutable RF- reference
        OrderReturnResponse received = service.receiveOrderReturn(
                owner, order.id(), requested.id(),
                new ReceiveOrderReturnRequest("RESELLABLE", "Sealed box"),
                EtagSupport.format(approved.version()));
        assertThat(received.status()).isEqualTo("APPROVED_PENDING_MANUAL_REFUND");
        assertThat(received.receivedCondition()).isEqualTo("RESELLABLE");
        assertThat(received.receivedAt()).isNotNull();
        assertThat(received.refundReference()).startsWith("RF-");
        assertThat(inventoryRepository.findByProductId(productId).orElseThrow().getAvailableQty())
                .isEqualTo(afterDelivery.getAvailableQty() + 1);

        RefundOperationEntity refundOp = refundOperationRepository.findByReturnRequestId(requested.id()).orElseThrow();
        assertThat(refundOp.getTxnRef()).isNull();
        assertThat(refundOp.getVnpTransactionNo()).isNull();
        assertThat(refundOp.getRefundReference()).isEqualTo(received.refundReference());

        // Step 3: Confirm manual refund on COD order -> REFUNDED + ORDER_REFUND_SUCCEEDED outbox
        OrderReturnResponse refunded = service.confirmManualRefund(
                owner, order.id(), requested.id(),
                new ConfirmManualRefundRequest("CASH-RECEIPT-001", "Paid cash to buyer"),
                EtagSupport.format(received.version()));
        assertThat(refunded.status()).isEqualTo("REFUNDED");
        assertThat(outboxEventRepository.findAll()).anySatisfy(ev -> {
            assertThat(ev.getEventType()).isEqualTo(DomainEventContracts.ORDER_REFUND_SUCCEEDED);
            assertThat(ev.getPayloadJson()).contains(requested.id().toString());
        });
    }

    @Test
    void receiveDamagedDoesNotRestockInventory() {
        String buyer = "buyer-" + UUID.randomUUID();
        UUID productId = CommerceDataInitializer.PRODUCT_AC_FILTER_ID;
        OrderResponse order = createAndDeliverCodOrder(buyer, 1);
        UUID lineId = order.lines().getFirst().id();
        ActorContext owner = orgOwner("owner-1", order.merchantId());

        InventoryEntity afterDelivery = inventoryRepository.findByProductId(productId).orElseThrow();
        OrderReturnResponse requested = service.createOrderReturnRequest(
                buyer, "Buyer", order.id(), lineId,
                new CreateOrderReturnRequest("REFUND", 1, "Broken"));
        OrderReturnResponse approved = service.resolveOrderReturnRequest(
                owner, order.id(), requested.id(),
                new ResolveOrderReturnRequest("APPROVE", "Send back"),
                EtagSupport.format(requested.version()));

        OrderReturnResponse received = service.receiveOrderReturn(
                owner, order.id(), requested.id(),
                new ReceiveOrderReturnRequest("DAMAGED", "Cracked"),
                EtagSupport.format(approved.version()));

        assertThat(received.status()).isEqualTo("APPROVED_PENDING_MANUAL_REFUND");
        assertThat(received.receivedCondition()).isEqualTo("DAMAGED");
        assertThat(inventoryRepository.findByProductId(productId).orElseThrow().getAvailableQty())
                .isEqualTo(afterDelivery.getAvailableQty());
    }

    @Test
    void legacyReturnAlreadyPendingManualRefundWithoutReceivedAtRemainsConfirmable() {
        String buyer = "buyer-" + UUID.randomUUID();
        OrderResponse order = createAndDeliverCodOrder(buyer, 1);
        UUID lineId = order.lines().getFirst().id();
        ActorContext owner = orgOwner("owner-1", order.merchantId());

        OrderReturnResponse requested = service.createOrderReturnRequest(
                buyer, "Buyer", order.id(), lineId,
                new CreateOrderReturnRequest("REFUND", 1, "Legacy return"));

        // Simulate legacy pre-migration row: already APPROVED_PENDING_MANUAL_REFUND, restocked=true, receivedAt=null
        OrderReturnRequestEntity entity = returnRequestRepository.findById(requested.id()).orElseThrow();
        entity.setStatus("APPROVED_PENDING_MANUAL_REFUND");
        entity.setRestocked(true);
        entity.setReceivedAt(null);
        OrderReturnRequestEntity savedLegacy = returnRequestRepository.saveAndFlush(entity);

        OrderReturnResponse confirmed = service.confirmManualRefund(
                owner, order.id(), savedLegacy.getId(),
                new ConfirmManualRefundRequest("LEGACY-BANK-01", "Legacy manual refund"),
                EtagSupport.format(savedLegacy.getVersion()));
        assertThat(confirmed.status()).isEqualTo("REFUNDED");
    }

    @Test
    void manualRefundClaimTakeoverFencingProofValidationAndFlagOffProtection() {
        appProperties.getCommerce().setManualRefundClaimEnabled(true);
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

        String buyer = "buyer-" + UUID.randomUUID();
        OrderResponse order = createAndDeliverCodOrder(buyer, 1);
        UUID lineId = order.lines().getFirst().id();
        ActorContext ownerA = orgOwner("owner-A", order.merchantId());
        ActorContext ownerB = orgOwner("owner-B", order.merchantId());

        OrderReturnResponse req = service.createOrderReturnRequest(
                buyer, "Buyer", order.id(), lineId,
                new CreateOrderReturnRequest("REFUND", 1, "Refund claim test"));
        OrderReturnResponse approved = service.resolveOrderReturnRequest(
                ownerA, order.id(), req.id(),
                new ResolveOrderReturnRequest("APPROVE", "OK"),
                EtagSupport.format(req.version()));
        OrderReturnResponse received = service.receiveOrderReturn(
                ownerA, order.id(), req.id(),
                new ReceiveOrderReturnRequest("RESELLABLE", "OK"),
                EtagSupport.format(approved.version()));

        // 1. Confirm without claim when flag is ON -> rejected
        assertThatThrownBy(() -> service.confirmManualRefund(
                ownerA, order.id(), req.id(),
                new ConfirmManualRefundRequest("BANK-1", "No claim", "BANK_TRANSFER", proofMediaId, 0L),
                EtagSupport.format(received.version())))
                .isInstanceOf(DomainException.class);

        // 2. Owner A claims -> PROCESSING_MANUAL, claimVersion = 1
        OrderReturnResponse claimed = service.claimManualRefund(
                ownerA, order.id(), req.id(), EtagSupport.format(received.version()));
        assertThat(claimed.refundStatus()).isEqualTo("PROCESSING_MANUAL");
        assertThat(claimed.claimedByProfileId()).isEqualTo("owner-A");
        assertThat(claimed.claimVersion()).isEqualTo(1L);
        assertThat(claimed.claimExpiresAt()).isNotNull();

        // 3. Owner B cannot claim again while already claimed
        assertThatThrownBy(() -> service.claimManualRefund(
                ownerB, order.id(), req.id(), EtagSupport.format(claimed.version())))
                .isInstanceOf(DomainException.class);

        // 4. Takeover without statementChecked=true -> rejected
        assertThatThrownBy(() -> service.takeoverManualRefund(
                ownerB, order.id(), req.id(),
                new TakeoverManualRefundRequest(false, "Did not check", 1L),
                EtagSupport.format(claimed.version())))
                .isInstanceOf(DomainException.class);

        // 4b. Takeover with stale expectedClaimVersion (even without If-Match) -> rejected with CONFLICT
        assertThatThrownBy(() -> service.takeoverManualRefund(
                ownerB, order.id(), req.id(),
                new TakeoverManualRefundRequest(true, "Stale version", 0L),
                null))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");

        // 5. Owner B takes over with statementChecked=true & expectedClaimVersion=1 -> claimVersion = 2
        OrderReturnResponse takenOver = service.takeoverManualRefund(
                ownerB, order.id(), req.id(),
                new TakeoverManualRefundRequest(true, "Checked bank statement: no transfer sent", 1L),
                EtagSupport.format(claimed.version()));
        assertThat(takenOver.claimedByProfileId()).isEqualTo("owner-B");
        assertThat(takenOver.claimVersion()).isEqualTo(2L);
        assertThat(takenOver.refundAmount()).isEqualTo(order.totalAmount());

        // 5b. Owner A delayed takeover with stale expectedClaimVersion=1 (no If-Match) -> rejected!
        assertThatThrownBy(() -> service.takeoverManualRefund(
                ownerA, order.id(), req.id(),
                new TakeoverManualRefundRequest(true, "Delayed stale takeover", 1L),
                null))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");

        // 6. P1.4: Even if manualRefundClaimEnabled is turned OFF now, PROCESSING_MANUAL STILL enforces ownership, claimVersion & proof!
        appProperties.getCommerce().setManualRefundClaimEnabled(false);

        // Owner A with stale claimVersion=1 -> rejected
        assertThatThrownBy(() -> service.confirmManualRefund(
                ownerA, order.id(), req.id(),
                new ConfirmManualRefundRequest("BANK-A", "Stale", "BANK_TRANSFER", proofMediaId, 1L),
                EtagSupport.format(takenOver.version())))
                .isInstanceOf(DomainException.class);

        // Owner B without proofMediaId -> rejected
        assertThatThrownBy(() -> service.confirmManualRefund(
                ownerB, order.id(), req.id(),
                new ConfirmManualRefundRequest("BANK-B", "Missing proof", "BANK_TRANSFER", null, 2L),
                EtagSupport.format(takenOver.version())))
                .isInstanceOf(DomainException.class);

        // Owner B with valid claimVersion=2 and PRIVATE_EVIDENCE proof -> REFUNDED + immutable
        OrderReturnResponse confirmed = service.confirmManualRefund(
                ownerB, order.id(), req.id(),
                new ConfirmManualRefundRequest("BANK-B-999", "Verified transfer", "BANK_TRANSFER", proofMediaId, 2L),
                EtagSupport.format(takenOver.version()));
        assertThat(confirmed.status()).isEqualTo("REFUNDED");
        assertThat(confirmed.refundStatus()).isEqualTo("REFUNDED");
        assertThat(confirmed.refundMethod()).isEqualTo("BANK_TRANSFER");
        assertThat(confirmed.proofMediaId()).isEqualTo(proofMediaId);
        assertThat(confirmed.proofObjectKey()).isEqualTo("private-evidence/" + proofMediaId + ".png");
        assertThat(confirmed.completedAt()).isNotNull();

        RefundOperationEntity op = refundOperationRepository.findByReturnRequestId(req.id()).orElseThrow();
        assertThat(op.getClaimAuditJson()).contains("CLAIM").contains("TAKEOVER").contains("CONFIRM");

        // Immutable once REFUNDED
        assertThatThrownBy(() -> service.confirmManualRefund(
                ownerB, order.id(), req.id(),
                new ConfirmManualRefundRequest("BANK-B-999", "Again", "BANK_TRANSFER", proofMediaId, 2L),
                EtagSupport.format(confirmed.version())))
                .isInstanceOf(DomainException.class);
    }
}
