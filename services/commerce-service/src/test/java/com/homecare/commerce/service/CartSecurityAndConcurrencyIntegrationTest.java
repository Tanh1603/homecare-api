package com.homecare.commerce.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import com.homecare.commerce.controller.CartController;
import com.homecare.commerce.dto.CartDtos.AddCartItemRequest;
import com.homecare.commerce.dto.CartDtos.CartResponse;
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
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.web.CorrelationIdSupport;

@SpringBootTest
@ActiveProfiles("test")
class CartSecurityAndConcurrencyIntegrationTest {

    @Autowired private WebApplicationContext webApplicationContext;
    @Autowired private CartController cartController;
    @Autowired private CartDomainService cartService;
    @Autowired private CartRepository cartRepository;
    @Autowired private CartItemRepository cartItemRepository;
    @Autowired private MerchantRepository merchantRepository;
    @Autowired private ProductRepository productRepository;
    @Autowired private InventoryRepository inventoryRepository;

    private ProductEntity productA1;
    private ProductEntity productA2;
    private ProductEntity productB1;

    @BeforeEach
    void setUp() {
        cartItemRepository.deleteAll();
        cartRepository.deleteAll();
        Instant now = Instant.now();
        MerchantEntity merchantA = merchantRepository.save(MerchantEntity.builder()
                .id(UUID.randomUUID())
                .organizationId(UUID.randomUUID())
                .ownerProfileId("owner-a-" + UUID.randomUUID())
                .name("Shop A")
                .city("HCMC")
                .ratingAvg(4.8)
                .status("ACTIVE")
                .createdAt(now)
                .build());
        MerchantEntity merchantB = merchantRepository.save(MerchantEntity.builder()
                .id(UUID.randomUUID())
                .organizationId(UUID.randomUUID())
                .ownerProfileId("owner-b-" + UUID.randomUUID())
                .name("Shop B")
                .city("HCMC")
                .ratingAvg(4.6)
                .status("ACTIVE")
                .createdAt(now)
                .build());
        productA1 = saveProduct(merchantA.getId(), "SKU-A1-" + UUID.randomUUID().toString().substring(0, 6), 100_000L, 10);
        productA2 = saveProduct(merchantA.getId(), "SKU-A2-" + UUID.randomUUID().toString().substring(0, 6), 150_000L, 10);
        productB1 = saveProduct(merchantB.getId(), "SKU-B1-" + UUID.randomUUID().toString().substring(0, 6), 200_000L, 10);
    }

    private ProductEntity saveProduct(UUID merchantId, String sku, long price, int stock) {
        ProductEntity p = productRepository.save(ProductEntity.builder()
                .id(UUID.randomUUID())
                .merchantId(merchantId)
                .sku(sku)
                .name("Product " + sku)
                .category("AC")
                .brand("Daikin")
                .unitPrice(price)
                .installable(false)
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

    private static Jwt jwtWithRoles(String sub, List<String> roles) {
        Jwt.Builder builder = Jwt.withTokenValue("tok-" + sub)
                .header("alg", "none")
                .subject(sub);
        if (roles != null) {
            builder.claim("roles", roles);
        }
        return builder.build();
    }

    @Test
    void enforcesCustomerRbacPolicyAcrossRoleCombinations() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(CorrelationIdSupport.REQUEST_ATTRIBUTE, "corr-cart-test");

        // Guest (null JWT) -> UNAUTHENTICATED
        DomainException guestEx = assertThrows(DomainException.class, () -> cartController.getCart(null, null, req));
        assertEquals(CommonErrorCode.UNAUTHENTICATED.name(), guestEx.errorCode());

        // Customer -> OK
        assertNotNull(cartController.getCart(jwtWithRoles("c-1", List.of("CUSTOMER")), null, req).getBody());

        // Default fresh signup (empty roles) -> OK
        assertNotNull(cartController.getCart(jwtWithRoles("c-empty", null), null, req).getBody());

        // Multi-role CUSTOMER + ORGANIZATION -> OK
        assertNotNull(cartController.getCart(jwtWithRoles("c-multi", List.of("CUSTOMER", "ORGANIZATION")), null, req).getBody());

        // Technician-only -> FORBIDDEN
        DomainException techEx = assertThrows(DomainException.class,
                () -> cartController.getCart(jwtWithRoles("t-only", List.of("TECHNICIAN")), null, req));
        assertEquals(CommonErrorCode.RESOURCE_FORBIDDEN.name(), techEx.errorCode());

        // Admin-only -> FORBIDDEN
        DomainException adminEx = assertThrows(DomainException.class,
                () -> cartController.getCart(jwtWithRoles("a-only", List.of("ADMIN")), null, req));
        assertEquals(CommonErrorCode.RESOURCE_FORBIDDEN.name(), adminEx.errorCode());

        // Organization-only -> FORBIDDEN
        DomainException orgEx = assertThrows(DomainException.class,
                () -> cartController.getCart(jwtWithRoles("o-only", List.of("ORGANIZATION")), null, req));
        assertEquals(CommonErrorCode.RESOURCE_FORBIDDEN.name(), orgEx.errorCode());
    }

    @Test
    void clearCartAndReplaceMerchantRejectStaleExpectedVersion() {
        String cust = "cust-ver-" + UUID.randomUUID();
        CartResponse c1 = cartService.addItem(cust, new AddCartItemRequest(productA1.getId(), 1, null, 0L, false));
        long staleVersion = c1.version();

        // Another device adds productA2 -> version advances
        CartResponse c2 = cartService.addItem(cust, new AddCartItemRequest(productA2.getId(), 1, null, staleVersion, false));
        assertTrue(c2.version() > staleVersion);

        // Stale clearCart is rejected and preserves both items
        DomainException clearEx = assertThrows(DomainException.class, () -> cartService.clearCart(cust, staleVersion));
        assertEquals(CommerceErrorCode.CART_VERSION_CONFLICT.name(), clearEx.errorCode());
        assertEquals(2, cartService.getCart(cust).items().size());

        // Stale replaceMerchant is rejected and preserves merchant A cart
        DomainException replaceEx = assertThrows(DomainException.class,
                () -> cartService.addItem(cust, new AddCartItemRequest(productB1.getId(), 1, null, staleVersion, true)));
        assertEquals(CommerceErrorCode.CART_VERSION_CONFLICT.name(), replaceEx.errorCode());
        assertEquals(2, cartService.getCart(cust).items().size());

        // Matching version succeeds
        CartResponse cleared = cartService.clearCart(cust, c2.version());
        assertTrue(cleared.items().isEmpty());
    }

    @Test
    void concurrentFirstCartCreationAndItemUpdatesDoNotCreateDuplicateCartsOrCorruptQuantities() throws Exception {
        String cust = "cust-race-" + UUID.randomUUID();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 1. Concurrent first-cart creation -> no duplicate carts, any loser maps to controlled conflict
            CountDownLatch createGate = new CountDownLatch(1);
            Callable<String> createTask = () -> {
                createGate.await(5, TimeUnit.SECONDS);
                try {
                    cartService.addItem(cust, new AddCartItemRequest(productA1.getId(), 1, null, 0L, false));
                    return "OK";
                } catch (DomainException ex) {
                    return ex.errorCode();
                } catch (DataIntegrityViolationException expected) {
                    MockHttpServletRequest mockReq = new MockHttpServletRequest();
                    mockReq.setAttribute(CorrelationIdSupport.REQUEST_ATTRIBUTE, "corr-race");
                    var resp = cartController.handleCartIntegrityConflict(expected, mockReq);
                    return resp.getBody() != null ? resp.getBody().errorCode() : "ERR";
                } catch (OptimisticLockingFailureException expected) {
                    MockHttpServletRequest mockReq = new MockHttpServletRequest();
                    mockReq.setAttribute(CorrelationIdSupport.REQUEST_ATTRIBUTE, "corr-race");
                    var resp = cartController.handleOptimisticLockConflict(expected, mockReq);
                    return resp.getBody() != null ? resp.getBody().errorCode() : "ERR";
                }
            };
            Future<String> f1 = pool.submit(createTask);
            Future<String> f2 = pool.submit(createTask);
            createGate.countDown();
            String r1 = f1.get(10, TimeUnit.SECONDS);
            String r2 = f2.get(10, TimeUnit.SECONDS);
            assertTrue("OK".equals(r1) || "OK".equals(r2));
            if (!"OK".equals(r1)) assertEquals(CommerceErrorCode.CART_VERSION_CONFLICT.name(), r1);
            if (!"OK".equals(r2)) assertEquals(CommerceErrorCode.CART_VERSION_CONFLICT.name(), r2);
            assertEquals(1, cartRepository.findByCustomerId(cust).stream().count());

            // 2. Concurrent updates with same expectedVersion -> await BOTH, assert EXACTLY ONE succeeds & ONE conflicts
            CartResponse current = cartService.getCart(cust);
            UUID itemId = current.items().get(0).id();
            long ver = current.version();
            CountDownLatch updateGate = new CountDownLatch(1);
            Callable<String> updateTask1 = () -> {
                updateGate.await(5, TimeUnit.SECONDS);
                try {
                    cartService.updateItem(cust, itemId, new UpdateCartItemRequest(3, ver));
                    return "OK_3";
                } catch (DomainException ex) {
                    return ex.errorCode();
                } catch (OptimisticLockingFailureException ex) {
                    return CommerceErrorCode.CART_VERSION_CONFLICT.name();
                }
            };
            Callable<String> updateTask2 = () -> {
                updateGate.await(5, TimeUnit.SECONDS);
                try {
                    cartService.updateItem(cust, itemId, new UpdateCartItemRequest(5, ver));
                    return "OK_5";
                } catch (DomainException ex) {
                    return ex.errorCode();
                } catch (OptimisticLockingFailureException ex) {
                    return CommerceErrorCode.CART_VERSION_CONFLICT.name();
                }
            };
            Future<String> u1 = pool.submit(updateTask1);
            Future<String> u2 = pool.submit(updateTask2);
            updateGate.countDown();
            String res1 = u1.get(10, TimeUnit.SECONDS);
            String res2 = u2.get(10, TimeUnit.SECONDS);
            int successes = (res1.startsWith("OK_") ? 1 : 0) + (res2.startsWith("OK_") ? 1 : 0);
            int conflicts = (CommerceErrorCode.CART_VERSION_CONFLICT.name().equals(res1) ? 1 : 0)
                    + (CommerceErrorCode.CART_VERSION_CONFLICT.name().equals(res2) ? 1 : 0);
            assertEquals(1, successes, "Expected exactly 1 winning update, got: " + res1 + ", " + res2);
            assertEquals(1, conflicts, "Expected exactly 1 CART_VERSION_CONFLICT, got: " + res1 + ", " + res2);

            CartResponse afterConcurrentUpdate = cartService.getCart(cust);
            int expectedQty = "OK_3".equals(res1) ? 3 : 5;
            assertEquals(expectedQty, afterConcurrentUpdate.items().get(0).quantity());
            assertEquals(ver + 1, afterConcurrentUpdate.version());

            // 3. Reconcile checkout only removes purchased line while preserving newly added item
            CartResponse afterAdd = cartService.addItem(cust, new AddCartItemRequest(productA2.getId(), 2, null, null, false));
            assertEquals(2, afterAdd.items().size());
            OrderLineEntity purchasedLine = OrderLineEntity.builder()
                    .id(UUID.randomUUID())
                    .productId(productA1.getId())
                    .quantity(afterAdd.items().stream().filter(i -> i.productId().equals(productA1.getId())).findFirst().orElseThrow().quantity())
                    .unitPrice(100_000L)
                    .build();
            cartService.reconcileAfterOrder(cust, List.of(purchasedLine), null);
            CartResponse afterCheckout = cartService.getCart(cust);
            assertEquals(1, afterCheckout.items().size());
            assertEquals(productA2.getId(), afterCheckout.items().get(0).productId());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void httpMockMvcReturns409AndCartVersionConflictEnvelopeOnStaleVersion() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();

        String cust = "cust-http-409-" + UUID.randomUUID();
        CartResponse c1 = cartService.addItem(cust, new AddCartItemRequest(productA1.getId(), 1, null, 0L, false));
        long staleVersion = c1.version();
        cartService.addItem(cust, new AddCartItemRequest(productA2.getId(), 1, null, staleVersion, false));

        mockMvc.perform(delete("/api/v1/cart")
                        .param("expectedVersion", String.valueOf(staleVersion))
                        .with(jwt().jwt(j -> j.subject(cust).claim("roles", List.of("CUSTOMER")))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.errorCode").value(CommerceErrorCode.CART_VERSION_CONFLICT.name()));
    }
}
