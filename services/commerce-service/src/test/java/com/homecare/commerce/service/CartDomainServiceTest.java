package com.homecare.commerce.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import com.homecare.commerce.client.ProviderOfferingClient;

import com.homecare.commerce.dto.CartDtos.AddCartItemRequest;
import com.homecare.commerce.dto.CartDtos.CartResponse;
import com.homecare.commerce.dto.CartDtos.SetCartInstallationRequest;
import com.homecare.commerce.dto.CartDtos.UpdateCartItemRequest;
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
import com.homecare.common.error.DomainException;
import com.homecare.provider.v1.VerifyOfferingResponse;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class CartDomainServiceTest {

    @Autowired private CartDomainService cartService;
    @Autowired private CartRepository cartRepository;
    @Autowired private CartItemRepository cartItemRepository;
    @Autowired private MerchantRepository merchantRepository;
    @Autowired private ProductRepository productRepository;
    @Autowired private InventoryRepository inventoryRepository;
    @MockitoBean private ProviderOfferingClient providerOfferingClient;

    private MerchantEntity merchantA;
    private MerchantEntity merchantB;
    private ProductEntity productA1;
    private ProductEntity productA2Installable;
    private ProductEntity productB1;

    @BeforeEach
    void setUp() {
        cartItemRepository.deleteAll();
        cartRepository.deleteAll();
        Instant now = Instant.now();
        merchantA = merchantRepository.save(MerchantEntity.builder()
                .id(UUID.randomUUID())
                .organizationId(UUID.randomUUID())
                .ownerProfileId("owner-a")
                .name("Shop A")
                .city("HCMC")
                .ratingAvg(4.8)
                .status("ACTIVE")
                .createdAt(now)
                .build());
        merchantB = merchantRepository.save(MerchantEntity.builder()
                .id(UUID.randomUUID())
                .organizationId(UUID.randomUUID())
                .ownerProfileId("owner-b")
                .name("Shop B")
                .city("HCMC")
                .ratingAvg(4.6)
                .status("ACTIVE")
                .createdAt(now)
                .build());
        productA1 = saveProduct(merchantA.getId(), "SKU-A1-" + UUID.randomUUID().toString().substring(0, 6), 100_000L, false, 5);
        productA2Installable = saveProduct(merchantA.getId(), "SKU-A2-" + UUID.randomUUID().toString().substring(0, 6), 5_000_000L, true, 3);
        productB1 = saveProduct(merchantB.getId(), "SKU-B1-" + UUID.randomUUID().toString().substring(0, 6), 200_000L, false, 4);
        when(providerOfferingClient.verify(any())).thenReturn(VerifyOfferingResponse.newBuilder()
                .setActive(true)
                .setProviderId(merchantA.getId().toString())
                .setCategory("AC_REPAIR_INSTALL")
                .build());
        when(providerOfferingClient.isInstallProviderAffiliated(any(), any())).thenReturn(true);
    }

    private ProductEntity saveProduct(UUID merchantId, String sku, long price, boolean installable, int stock) {
        ProductEntity p = productRepository.save(ProductEntity.builder()
                .id(UUID.randomUUID())
                .merchantId(merchantId)
                .sku(sku)
                .name("Product " + sku)
                .category("AC")
                .brand("Daikin")
                .unitPrice(price)
                .installable(installable)
                .defaultInstallCategory(installable ? "AC_REPAIR_INSTALL" : null)
                .status("ACTIVE")
                .build());
        inventoryRepository.save(InventoryEntity.builder()
                .id(UUID.randomUUID())
                .productId(p.getId())
                .availableQty(stock)
                .reservedQty(0)
                .updatedAt(Instant.now())
                .build());
        return p;
    }

    @Test
    void emptyCartAndAddUpdateRemoveWithDeviceLineSeparation() {
        String cust = "cust-" + UUID.randomUUID();
        CartResponse empty = cartService.getCart(cust);
        assertNull(empty.cartId());
        assertEquals(0L, empty.version());
        assertTrue(empty.items().isEmpty());

        UUID dev1 = UUID.randomUUID();
        UUID dev2 = UUID.randomUUID();
        CartResponse c1 = cartService.addItem(cust, new AddCartItemRequest(productA1.getId(), 1, dev1, 0L, false));
        assertEquals(1, c1.items().size());
        assertEquals(100_000L, c1.subtotal());
        assertEquals("Shop A", c1.merchantName());

        // Same product + different device -> separate line
        CartResponse c2 = cartService.addItem(cust, new AddCartItemRequest(productA1.getId(), 2, dev2, c1.version(), false));
        assertEquals(2, c2.items().size());
        assertEquals(3, c2.totalQuantity());
        assertEquals(300_000L, c2.subtotal());

        // Same product + same device -> increments quantity
        CartResponse c3 = cartService.addItem(cust, new AddCartItemRequest(productA1.getId(), 1, dev1, c2.version(), false));
        assertEquals(2, c3.items().size());
        assertEquals(4, c3.totalQuantity());

        UUID itemId = c3.items().getFirst().id();
        CartResponse c4 = cartService.updateItem(cust, itemId, new UpdateCartItemRequest(0, c3.version()));
        assertEquals(1, c4.items().size());

        CartResponse c5 = cartService.removeItem(cust, c4.items().getFirst().id(), c4.version());
        assertTrue(c5.items().isEmpty());
        assertNull(c5.merchantId());
    }

    @Test
    void enforcesSingleMerchantReplaceMerchantAndVersionConflict() {
        String cust = "cust-" + UUID.randomUUID();
        CartResponse c1 = cartService.addItem(cust, new AddCartItemRequest(productA1.getId(), 1, null, null, false));

        // Different merchant without replaceMerchant -> 409 MIXED_MERCHANT_CART
        DomainException mixed = assertThrows(DomainException.class,
                () -> cartService.addItem(cust, new AddCartItemRequest(productB1.getId(), 1, null, c1.version(), false)));
        assertEquals(CommerceErrorCode.MIXED_MERCHANT_CART.name(), mixed.errorCode());

        // Stale expectedVersion -> 409 CART_VERSION_CONFLICT
        DomainException conflict = assertThrows(DomainException.class,
                () -> cartService.addItem(cust, new AddCartItemRequest(productA1.getId(), 1, null, c1.version() + 99, false)));
        assertEquals(CommerceErrorCode.CART_VERSION_CONFLICT.name(), conflict.errorCode());

        // replaceMerchant=true clears old merchant items and switches
        CartResponse replaced = cartService.addItem(cust, new AddCartItemRequest(productB1.getId(), 2, null, c1.version(), true));
        assertEquals(merchantB.getId(), replaced.merchantId());
        assertEquals(1, replaced.items().size());
        assertEquals(400_000L, replaced.subtotal());
    }

    @Test
    void enforcesStockLimitAndOwnershipIsolation() {
        String custA = "cust-a-" + UUID.randomUUID();
        String custB = "cust-b-" + UUID.randomUUID();
        CartResponse a = cartService.addItem(custA, new AddCartItemRequest(productA1.getId(), 2, null, null, false));
        UUID itemA = a.items().getFirst().id();

        DomainException overStock = assertThrows(DomainException.class,
                () -> cartService.addItem(custA, new AddCartItemRequest(productA1.getId(), 4, null, null, false)));
        assertEquals(CommerceErrorCode.STOCK_INSUFFICIENT.name(), overStock.errorCode());

        // Customer B cannot modify Customer A's cart item
        cartService.addItem(custB, new AddCartItemRequest(productA1.getId(), 1, null, null, false));
        DomainException notFound = assertThrows(DomainException.class,
                () -> cartService.updateItem(custB, itemA, new UpdateCartItemRequest(1, null)));
        assertEquals(CommerceErrorCode.CART_ITEM_NOT_FOUND.name(), notFound.errorCode());
    }

    @Test
    void installationSelectionValidatesSingleInstallableAndAutoClears() {
        String cust = "cust-" + UUID.randomUUID();
        UUID offeringId = UUID.randomUUID();
        CartResponse c1 = cartService.addItem(cust, new AddCartItemRequest(productA2Installable.getId(), 1, null, null, false));
        CartResponse withInstall = cartService.setInstallation(cust, new SetCartInstallationRequest(offeringId, productA2Installable.getId(), c1.version()));
        assertEquals(offeringId, withInstall.installationOfferingId());
        assertEquals(productA2Installable.getId(), withInstall.installationProductId());

        // Adding another unit of installable product (total qty=2) auto-clears installation
        CartResponse qty2 = cartService.addItem(cust, new AddCartItemRequest(productA2Installable.getId(), 1, null, withInstall.version(), false));
        assertNull(qty2.installationOfferingId());
        assertNull(qty2.installationProductId());

        DomainException invalid = assertThrows(DomainException.class,
                () -> cartService.setInstallation(cust, new SetCartInstallationRequest(offeringId, productA2Installable.getId(), qty2.version())));
        assertEquals(CommerceErrorCode.CART_INSTALLATION_INVALID.name(), invalid.errorCode());
    }

    @Test
    void installationSelectionRejectsMismatchedOrMissingCategory() {
        String cust = "cust-cat-" + UUID.randomUUID();
        UUID wrongOfferingId = UUID.randomUUID();
        when(providerOfferingClient.verify(wrongOfferingId)).thenReturn(VerifyOfferingResponse.newBuilder()
                .setActive(true)
                .setProviderId(merchantA.getId().toString())
                .setCategory("WASHER_CLEANING_REPAIR")
                .build());
        CartResponse c1 = cartService.addItem(cust, new AddCartItemRequest(productA2Installable.getId(), 1, null, null, false));
        DomainException mismatch = assertThrows(DomainException.class,
                () -> cartService.setInstallation(cust, new SetCartInstallationRequest(wrongOfferingId, productA2Installable.getId(), c1.version())));
        assertEquals(CommerceErrorCode.CART_INSTALLATION_INVALID.name(), mismatch.errorCode());

        // Fail-closed when product is missing defaultInstallCategory
        productA2Installable.setDefaultInstallCategory(null);
        productRepository.saveAndFlush(productA2Installable);
        UUID matchingOfferingId = UUID.randomUUID();
        DomainException missingCat = assertThrows(DomainException.class,
                () -> cartService.setInstallation(cust, new SetCartInstallationRequest(matchingOfferingId, productA2Installable.getId(), c1.version())));
        assertEquals(CommerceErrorCode.CART_INSTALLATION_INVALID.name(), missingCat.errorCode());
    }

    @Test
    void reconcileAfterOrderRemovesOnlyPurchasedQuantitiesAndKeepsConcurrentItems() {
        String cust = "cust-" + UUID.randomUUID();
        UUID offeringId = UUID.randomUUID();
        CartResponse c1 = cartService.addItem(cust, new AddCartItemRequest(productA1.getId(), 3, null, null, false));
        CartResponse c2 = cartService.addItem(cust, new AddCartItemRequest(productA2Installable.getId(), 1, null, c1.version(), false));
        CartResponse c3 = cartService.setInstallation(cust, new SetCartInstallationRequest(offeringId, productA2Installable.getId(), c2.version()));
        assertNotNull(c3.installationOfferingId());

        // Simulate checkout purchasing 2 units of productA1 (leaving 1) and the installable productA2
        OrderLineEntity line1 = OrderLineEntity.builder()
                .productId(productA1.getId())
                .quantity(2)
                .targetDeviceId(null)
                .build();
        OrderLineEntity line2 = OrderLineEntity.builder()
                .productId(productA2Installable.getId())
                .quantity(1)
                .targetDeviceId(null)
                .build();
        cartService.reconcileAfterOrder(cust, List.of(line1, line2), offeringId);

        CartResponse after = cartService.getCart(cust);
        assertEquals(1, after.items().size());
        assertEquals(productA1.getId(), after.items().getFirst().productId());
        assertEquals(1, after.items().getFirst().quantity());
        assertNull(after.installationOfferingId());
        assertEquals(merchantA.getId(), after.merchantId());

        // Older clients without a server cart are safely a no-op
        cartService.reconcileAfterOrder("legacy-client-no-cart", List.of(line1), null);
    }
}
