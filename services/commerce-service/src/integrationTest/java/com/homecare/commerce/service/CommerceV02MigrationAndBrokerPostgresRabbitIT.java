package com.homecare.commerce.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.sql.DriverManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import com.homecare.commerce.client.HouseholdAddressClient;
import com.homecare.commerce.client.ProviderOfferingClient;
import com.homecare.commerce.client.ProviderOrgClient;
import com.homecare.commerce.dto.CommerceDtos.CreateOrderRequest;
import com.homecare.commerce.dto.CommerceDtos.CreateOrderReturnRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderLineRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderResponse;
import com.homecare.commerce.dto.CommerceDtos.PaymentAttemptResponse;
import com.homecare.commerce.entity.InventoryEntity;
import com.homecare.commerce.entity.MerchantEntity;
import com.homecare.commerce.entity.ProductEntity;
import com.homecare.commerce.repository.CommerceProcessedEventRepository;
import com.homecare.commerce.repository.InventoryRepository;
import com.homecare.commerce.repository.MerchantRepository;
import com.homecare.commerce.service.CommerceDomainService.ClaimPartsCommand;
import com.homecare.commerce.service.CommerceDomainService.ReleasePartsCommand;
import com.homecare.commerce.repository.OrderComponentSnapshotRepository;
import com.homecare.commerce.repository.OrderLineRepository;
import com.homecare.commerce.repository.PartsClaimOperationRepository;
import com.homecare.commerce.repository.ProductRepository;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.provider.v1.VerifyOfferingResponse;

import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@Testcontainers
class CommerceV02MigrationAndBrokerPostgresRabbitIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Container
    @ServiceConnection
    static RabbitMQContainer rabbitmq = new RabbitMQContainer("rabbitmq:3.13-alpine");

    @Autowired CommerceDomainService service;
    @Autowired VnpaySandboxStrategy vnpayStrategy;
    @Autowired ProductRepository productRepository;
    @Autowired InventoryRepository inventoryRepository;
    @Autowired MerchantRepository merchantRepository;
    @Autowired OrderComponentSnapshotRepository componentSnapshotRepository;
    @Autowired OrderLineRepository orderLineRepository;
    @Autowired PartsClaimOperationRepository partsClaimOperationRepository;
    @Autowired CommerceProcessedEventRepository processedEventRepository;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired RabbitTemplate rabbitTemplate;
    @Autowired ObjectMapper objectMapper;

    @MockitoBean ProviderOrgClient providerOrgClient;
    @MockitoBean HouseholdAddressClient householdAddressClient;
    @MockitoBean ProviderOfferingClient providerOfferingClient;

    @Test
    void upgradesSeededPreV02PostgresSchemaThroughV02MigrationsAndPreservesV01Rows() throws Exception {
        try (PostgreSQLContainer upgradeDb = new PostgreSQLContainer("postgres:16-alpine")) {
            upgradeDb.start();
            try (var conn = DriverManager.getConnection(
                    upgradeDb.getJdbcUrl(), upgradeDb.getUsername(), upgradeDb.getPassword());
                 var stmt = conn.createStatement()) {
                stmt.execute("""
                        CREATE TABLE merchants (
                            id UUID PRIMARY KEY,
                            organization_id UUID NOT NULL,
                            name VARCHAR(255) NOT NULL,
                            status VARCHAR(32) NOT NULL
                        );
                        CREATE TABLE payment_attempts (id UUID PRIMARY KEY, order_id UUID NOT NULL);
                        CREATE TABLE orders (
                            id UUID PRIMARY KEY,
                            buyer_profile_id VARCHAR(255) NOT NULL,
                            merchant_id UUID NOT NULL,
                            shipping_address TEXT NOT NULL,
                            total_amount BIGINT NOT NULL,
                            status VARCHAR(32) NOT NULL,
                            payment_status VARCHAR(32) NOT NULL
                        );
                        CREATE TABLE order_lines (
                            id UUID PRIMARY KEY,
                            order_id UUID NOT NULL,
                            product_id UUID NOT NULL,
                            product_name VARCHAR(255) NOT NULL,
                            quantity INT NOT NULL,
                            unit_price BIGINT NOT NULL,
                            line_total BIGINT NOT NULL,
                            fulfillment_status VARCHAR(32) NOT NULL
                        );
                        CREATE TABLE order_component_snapshots (
                            id UUID PRIMARY KEY,
                            order_id UUID NOT NULL,
                            order_line_id UUID NOT NULL,
                            component_type VARCHAR(32) NOT NULL,
                            allocated_gross_amount BIGINT NOT NULL,
                            refundable_remaining_amount BIGINT NOT NULL
                        );
                        CREATE TABLE order_return_requests (
                            id UUID PRIMARY KEY,
                            order_id UUID NOT NULL,
                            order_line_id UUID NOT NULL,
                            quantity INT NOT NULL,
                            status VARCHAR(32) NOT NULL
                        );
                        INSERT INTO merchants (id, organization_id, name, status)
                        VALUES ('11111111-1111-1111-1111-111111111111', '11111111-1111-1111-1111-111111111111', 'V01 Shop', 'ACTIVE');
                        INSERT INTO orders (id, buyer_profile_id, merchant_id, shipping_address, total_amount, status, payment_status)
                        VALUES ('22222222-2222-2222-2222-222222222222', 'buyer-v01', '11111111-1111-1111-1111-111111111111', '12 Le Loi', 500000, 'DELIVERED', 'PAID');
                        INSERT INTO order_lines (id, order_id, product_id, product_name, quantity, unit_price, line_total, fulfillment_status)
                        VALUES ('33333333-3333-3333-3333-333333333333', '22222222-2222-2222-2222-222222222222', '44444444-4444-4444-4444-444444444444', 'V01 Delivered Part', 2, 250000, 500000, 'DELIVERED');
                        INSERT INTO order_component_snapshots (id, order_id, order_line_id, component_type, allocated_gross_amount, refundable_remaining_amount)
                        VALUES ('55555555-5555-5555-5555-555555555555', '22222222-2222-2222-2222-222222222222', '33333333-3333-3333-3333-333333333333', 'PRODUCT', 500000, 500000);
                        INSERT INTO order_return_requests (id, order_id, order_line_id, quantity, status)
                        VALUES ('66666666-6666-6666-6666-666666666666', '22222222-2222-2222-2222-222222222222', '33333333-3333-3333-3333-333333333333', 1, 'REQUESTED');
                        """);

                Flyway flyway = Flyway.configure()
                        .dataSource(upgradeDb.getJdbcUrl(), upgradeDb.getUsername(), upgradeDb.getPassword())
                        .locations("classpath:db/migration")
                        .baselineOnMigrate(true)
                        .baselineVersion("20261205_01")
                        .load();
                flyway.migrate();
                flyway.validate();

                try (var rs = stmt.executeQuery("""
                        SELECT ol.delivered_quantity, ol.parts_consumed_qty,
                               ocs.product_ready, ocs.entitlement_status, m.last_lifecycle_event_at
                        FROM order_lines ol
                        JOIN order_component_snapshots ocs ON ocs.order_line_id = ol.id
                        JOIN merchants m ON m.id = '11111111-1111-1111-1111-111111111111'
                        WHERE ol.id = '33333333-3333-3333-3333-333333333333'
                        """)) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt("delivered_quantity")).isEqualTo(2);
                    assertThat(rs.getInt("parts_consumed_qty")).isZero();
                    assertThat(rs.getBoolean("product_ready")).isFalse();
                    assertThat(rs.getString("entitlement_status")).isEqualTo("NOT_APPLICABLE");
                    assertThat(rs.getTimestamp("last_lifecycle_event_at")).isNull();
                }

                try (var colRs = stmt.executeQuery("""
                        SELECT count(*) FROM information_schema.columns
                        WHERE table_schema = 'public' AND (
                            (table_name = 'order_lines' AND column_name = 'parts_consumed_qty')
                            OR (table_name = 'order_component_snapshots' AND column_name IN ('product_ready', 'entitlement_status', 'installation_booking_id'))
                            OR (table_name = 'order_return_requests' AND column_name = 'returned_unit_keys')
                            OR (table_name = 'merchants' AND column_name = 'last_lifecycle_event_at')
                        )
                        """)) {
                    assertThat(colRs.next()).isTrue();
                    assertThat(colRs.getInt(1)).isEqualTo(6);
                }
            }
        }
    }

    @Test
    void enforcesConcurrentPostgresRowLocksAndRoutesRealRabbitMqOrganizationEvents() throws Exception {
        UUID installableId = UUID.randomUUID();
        UUID partId = UUID.randomUUID();
        UUID addrId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID offeringId = UUID.randomUUID();

        productRepository.saveAndFlush(ProductEntity.builder()
                .id(installableId).merchantId(CommerceDataInitializer.MERCHANT_1_ID)
                .sku("IT-AC-" + UUID.randomUUID().toString().substring(0, 6))
                .name("AC IT").category("AC").brand("Daikin").productType("LARGE_APPLIANCE")
                .unitPrice(7_000_000L).warrantyMonths(24).returnWindowDays(7)
                .installable(true).defaultInstallCategory("AC_REPAIR_INSTALL")
                .status(EntityStatus.ACTIVE.name()).createdAt(Instant.now()).build());
        inventoryRepository.saveAndFlush(InventoryEntity.builder()
                .id(UUID.randomUUID()).productId(installableId).availableQty(10).reservedQty(0).updatedAt(Instant.now()).build());

        productRepository.saveAndFlush(ProductEntity.builder()
                .id(partId).merchantId(CommerceDataInitializer.MERCHANT_1_ID)
                .sku("IT-PART-" + UUID.randomUUID().toString().substring(0, 6))
                .name("Sensor IT").category("OTHER").brand("Daikin").productType("SMALL_PART")
                .unitPrice(150_000L).warrantyMonths(6).returnWindowDays(7)
                .installable(false).status(EntityStatus.ACTIVE.name()).createdAt(Instant.now()).build());
        inventoryRepository.saveAndFlush(InventoryEntity.builder()
                .id(UUID.randomUUID()).productId(partId).availableQty(10).reservedQty(0).updatedAt(Instant.now()).build());

        when(householdAddressClient.resolveUserAddress(addrId, "it-buyer"))
                .thenReturn(new HouseholdAddressClient.ResolvedShippingAddress(
                        addrId, "An", "0900001122", "10 Le Loi", "001", "P1", "79", "HCM",
                        "10 Le Loi, HCM", 10.7, 106.6));
        when(providerOfferingClient.verify(offeringId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(offeringId.toString()).setProviderId(providerId.toString())
                        .setName("Install IT").setCategory("AC_REPAIR_INSTALL")
                        .setBasePrice(350_000L).setActive(true).build());
        when(providerOfferingClient.isInstallProviderAffiliated(CommerceDataInitializer.MERCHANT_1_ID, providerId))
                .thenReturn(true);

        OrderResponse order = service.createOrder("it-buyer", CreateOrderRequest.builder()
                .items(List.of(new OrderLineRequest(installableId, 1), new OrderLineRequest(partId, 2)))
                .shippingAddress("10 Le Loi")
                .shippingAddressId(addrId)
                .installOfferingId(offeringId)
                .serviceAddressId(addrId)
                .installProviderId(providerId)
                .installConsentAccepted(true)
                .installConsentVersion("v0.2-d01")
                .build());
        PaymentAttemptResponse attempt = service.createPaymentAttempt("it-buyer", order.id());
        Map<String, String> ipn = new HashMap<>();
        ipn.put("vnp_TxnRef", attempt.txnRef());
        ipn.put("vnp_Amount", String.valueOf(attempt.amount() * 100L));
        ipn.put("vnp_ResponseCode", "00");
        ipn.put("vnp_TmnCode", "HOMECARE01");
        ipn.put("vnp_SecureHash", vnpayStrategy.signParamsForTest(ipn));
        service.handleVnpayIpn(ipn);

        UUID installLineId = order.lines().stream().filter(l -> installableId.equals(l.productId())).findFirst().orElseThrow().id();
        UUID partLineId = order.lines().stream().filter(l -> partId.equals(l.productId())).findFirst().orElseThrow().id();
        ActorContext adminActor = new ActorContext(
                "admin-it", AccessMode.PERSONAL, null, Set.of(RbacConstants.ROLE_ADMIN), Set.of(), Set.of(), Set.of());
        service.fulfillOrderLine(adminActor, order.id(), installLineId);
        service.fulfillOrderLine(adminActor, order.id(), partLineId);

        // Concurrent installation claim race on PostgreSQL FOR UPDATE lock -> exactly 1 wins
        var pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch gate1 = new CountDownLatch(1);
            List<Callable<Boolean>> installTasks = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                installTasks.add(() -> {
                    gate1.await();
                    return service.claimInstallationEntitlement(
                            installLineId, "it-buyer", UUID.randomUUID(), providerId, offeringId).claimed();
                });
            }
            List<Future<Boolean>> installFutures = new ArrayList<>();
            for (var t : installTasks) installFutures.add(pool.submit(t));
            gate1.countDown();
            int installWins = 0;
            for (var f : installFutures) if (Boolean.TRUE.equals(f.get(15, TimeUnit.SECONDS))) installWins++;
            assertThat(installWins).isEqualTo(1);

            // Concurrent parts attribution race on PostgreSQL FOR UPDATE lock -> max 2 units claimed
            CountDownLatch gate2 = new CountDownLatch(1);
            List<Callable<Boolean>> partTasks = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                partTasks.add(() -> {
                    gate2.await();
                    return service.claimPartsOrderLine(ClaimPartsCommand.builder()
                            .orderLineId(partLineId).customerProfileId("it-buyer")
                            .quantity(1).bookingId(UUID.randomUUID()).build()).claimed();
                });
            }
            List<Future<Boolean>> partFutures = new ArrayList<>();
            for (var t : partTasks) partFutures.add(pool.submit(t));
            gate2.countDown();
            int partWins = 0;
            for (var f : partFutures) if (Boolean.TRUE.equals(f.get(15, TimeUnit.SECONDS))) partWins++;
            assertThat(partWins).isEqualTo(2);
            assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }

        // Real RabbitMQ broker routing test for organization.banned.v1 -> delayed approve -> appeal restored
        UUID orgId = UUID.randomUUID();
        merchantRepository.saveAndFlush(MerchantEntity.builder()
                .id(orgId).organizationId(orgId).ownerProfileId("owner-it-1")
                .name("Broker Test Merchant").city("HCM").ratingAvg(5.0).status("ACTIVE").build());

        Instant t1 = Instant.now();
        rabbitTemplate.convertAndSend(DomainEventContracts.EXCHANGE, DomainEventContracts.ORG_BANNED,
                objectMapper.writeValueAsString(Map.of(
                        DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString(),
                        DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.ORG_BANNED,
                        DomainEventContracts.FIELD_OCCURRED_AT, t1.toString(),
                        DomainEventContracts.FIELD_DATA, Map.of("organizationId", orgId.toString()))));

        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(merchantRepository.findByOrganizationId(orgId).orElseThrow().getStatus()).isEqualTo("BANNED"));

        // Non-appeal approved event arriving over broker does NOT resurrect BANNED merchant
        rabbitTemplate.convertAndSend(DomainEventContracts.EXCHANGE, DomainEventContracts.ORG_APPROVED,
                objectMapper.writeValueAsString(Map.of(
                        DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString(),
                        DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.ORG_APPROVED,
                        DomainEventContracts.FIELD_OCCURRED_AT, t1.plusSeconds(1).toString(),
                        DomainEventContracts.FIELD_DATA, Map.of(
                                "organizationId", orgId.toString(),
                                "type", "COMMERCE",
                                "appealRestored", false))));
        Thread.sleep(400);
        assertThat(merchantRepository.findByOrganizationId(orgId).orElseThrow().getStatus()).isEqualTo("BANNED");

        // Verified appeal restoration restores merchant over broker
        rabbitTemplate.convertAndSend(DomainEventContracts.EXCHANGE, DomainEventContracts.ORG_APPROVED,
                objectMapper.writeValueAsString(Map.of(
                        DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString(),
                        DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.ORG_APPROVED,
                        DomainEventContracts.FIELD_OCCURRED_AT, t1.plusSeconds(2).toString(),
                        DomainEventContracts.FIELD_DATA, Map.of(
                                "organizationId", orgId.toString(),
                                "type", "COMMERCE",
                                "appealRestored", true))));
        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(merchantRepository.findByOrganizationId(orgId).orElseThrow().getStatus()).isEqualTo("ACTIVE"));
    }

    @Test
    void concurrentCheckoutAndPaymentReplayAcrossIndependentTransactions() throws Exception {
        UUID partId = UUID.randomUUID();
        UUID addrId = UUID.randomUUID();
        UUID targetDeviceId = UUID.randomUUID();
        productRepository.saveAndFlush(ProductEntity.builder()
                .id(partId).merchantId(CommerceDataInitializer.MERCHANT_1_ID)
                .sku("IT-REC-" + UUID.randomUUID().toString().substring(0, 6))
                .name("Relay Recovery IT").category("OTHER").brand("Daikin").productType("SMALL_PART")
                .unitPrice(120_000L).warrantyMonths(6).returnWindowDays(7)
                .installable(false).status(EntityStatus.ACTIVE.name()).createdAt(Instant.now()).build());
        inventoryRepository.saveAndFlush(InventoryEntity.builder()
                .id(UUID.randomUUID()).productId(partId).availableQty(10).reservedQty(0).updatedAt(Instant.now()).build());

        when(householdAddressClient.resolveUserAddress(addrId, "checkout-buyer"))
                .thenReturn(new HouseholdAddressClient.ResolvedShippingAddress(
                        addrId, "Binh", "0900002233", "20 Tran Phu", "001", "P1", "79", "HCM",
                        "20 Tran Phu, HCM", 10.7, 106.6));
        when(householdAddressClient.verifyDevice(targetDeviceId, "checkout-buyer"))
                .thenReturn(new HouseholdAddressClient.ResolvedDevice(
                        targetDeviceId, "AIR_CONDITIONER", "Daikin", "FTKZ35"));

        var request = CreateOrderRequest.builder()
                .items(List.of(new OrderLineRequest(partId, 2, targetDeviceId, null, true)))
                .shippingAddress("20 Tran Phu").shippingAddressId(addrId).build();
        String key = UUID.randomUUID().toString();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var barrier = new CyclicBarrier(2);
            Callable<UUID> checkout = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return service.createOrder("checkout-buyer", null, request, key).id();
            };
            var orders = executor.invokeAll(List.of(checkout, checkout));
            UUID id = orders.getFirst().get();
            assertThat(orders.getLast().get()).isEqualTo(id);
            assertThat(jdbcTemplate.queryForObject("select reserved_qty from inventories where product_id = ?",
                    Integer.class, partId)).isEqualTo(2);
            Callable<String> pay = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return service.createPaymentAttempt("checkout-buyer", id, null, key).txnRef();
            };
            var attempts = executor.invokeAll(List.of(pay, pay));
            assertThat(attempts.getFirst().get()).isEqualTo(attempts.getLast().get());
        }
    }

    @Test
    void enforcesConcurrentIdempotentPartsClaimReturnRaceAndRabbitRecoveryOnRealPostgresAndBroker() throws Exception {
        UUID partId = UUID.randomUUID();
        UUID addrId = UUID.randomUUID();
        UUID targetDeviceId = UUID.randomUUID();
        productRepository.saveAndFlush(ProductEntity.builder()
                .id(partId).merchantId(CommerceDataInitializer.MERCHANT_1_ID)
                .sku("IT-REC-" + UUID.randomUUID().toString().substring(0, 6))
                .name("Relay Recovery IT").category("OTHER").brand("Daikin").productType("SMALL_PART")
                .unitPrice(120_000L).warrantyMonths(6).returnWindowDays(7)
                .installable(false).status(EntityStatus.ACTIVE.name()).createdAt(Instant.now()).build());
        inventoryRepository.saveAndFlush(InventoryEntity.builder()
                .id(UUID.randomUUID()).productId(partId).availableQty(10).reservedQty(0).updatedAt(Instant.now()).build());

        when(householdAddressClient.resolveUserAddress(addrId, "it-rec-buyer"))
                .thenReturn(new HouseholdAddressClient.ResolvedShippingAddress(
                        addrId, "Binh", "0900002233", "20 Tran Phu", "001", "P1", "79", "HCM",
                        "20 Tran Phu, HCM", 10.7, 106.6));
        when(householdAddressClient.verifyDevice(targetDeviceId, "it-rec-buyer"))
                .thenReturn(new HouseholdAddressClient.ResolvedDevice(
                        targetDeviceId, "AIR_CONDITIONER", "Daikin", "FTKZ35"));

        OrderResponse order = service.createOrder("it-rec-buyer", CreateOrderRequest.builder()
                .items(List.of(new OrderLineRequest(partId, 2, targetDeviceId, null, true)))
                .shippingAddress("20 Tran Phu")
                .shippingAddressId(addrId)
                .build());
        PaymentAttemptResponse attempt = service.createPaymentAttempt("it-rec-buyer", order.id());
        Map<String, String> ipn = new HashMap<>();
        ipn.put("vnp_TxnRef", attempt.txnRef());
        ipn.put("vnp_Amount", String.valueOf(attempt.amount() * 100L));
        ipn.put("vnp_ResponseCode", "00");
        ipn.put("vnp_TmnCode", "HOMECARE01");
        ipn.put("vnp_SecureHash", vnpayStrategy.signParamsForTest(ipn));
        service.handleVnpayIpn(ipn);

        UUID partLineId = order.lines().getFirst().id();
        ActorContext adminActor = new ActorContext(
                "admin-rec-it", AccessMode.PERSONAL, null, Set.of(RbacConstants.ROLE_ADMIN), Set.of(), Set.of(), Set.of());
        service.fulfillOrderLine(adminActor, order.id(), partLineId);

        // 1. Concurrent identical claimOperationId retries serialize cleanly -> strictly 1 unit consumed
        UUID bookingId = UUID.randomUUID();
        String sameOpId = "pu:" + UUID.randomUUID();
        var pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch gateSame = new CountDownLatch(1);
            List<Future<Boolean>> sameFutures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                sameFutures.add(pool.submit(() -> {
                    gateSame.await();
                    return service.claimPartsOrderLine(ClaimPartsCommand.builder()
                            .orderLineId(partLineId).customerProfileId("it-rec-buyer")
                            .targetDeviceId(targetDeviceId).quantity(1).bookingId(bookingId)
                            .claimOperationId(sameOpId).expectedProductId(partId).build()).claimed();
                }));
            }
            gateSame.countDown();
            for (var f : sameFutures) {
                assertThat(f.get(15, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);
            assertThat(partsClaimOperationRepository.findById(sameOpId).orElseThrow().getStatus()).isEqualTo("CLAIMED");

            // 2. Concurrent second claim (1 unit) vs full-line return (2 units) -> mutually bounded by delivered qty (2)
            CountDownLatch gateRace = new CountDownLatch(1);
            Future<Boolean> secondClaimFuture = pool.submit(() -> {
                gateRace.await();
                return service.claimPartsOrderLine(ClaimPartsCommand.builder()
                        .orderLineId(partLineId).customerProfileId("it-rec-buyer")
                        .targetDeviceId(targetDeviceId).quantity(1).bookingId(bookingId)
                        .claimOperationId("pu:" + UUID.randomUUID()).expectedProductId(partId).build()).claimed();
            });
            Future<Boolean> returnFuture = pool.submit(() -> {
                gateRace.await();
                try {
                    service.createOrderReturnRequest("it-rec-buyer", "Binh", order.id(), partLineId,
                            new CreateOrderReturnRequest("REFUND", 2, "Damaged"));
                    return true;
                } catch (RuntimeException ex) {
                    return false;
                }
            });
            gateRace.countDown();
            boolean secondClaimed = secondClaimFuture.get(15, TimeUnit.SECONDS);
            boolean returnCreated = returnFuture.get(15, TimeUnit.SECONDS);
            assertThat(returnCreated).isFalse();
            assertThat(secondClaimed).isTrue();
            assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }

        // 3. RabbitMQ parts claim release recovery message decrements consumed qty cleanly & is idempotent on replay
        UUID recoveryEventId = UUID.randomUUID();
        String recoveryPayload = objectMapper.writeValueAsString(Map.of(
                DomainEventContracts.FIELD_EVENT_ID, recoveryEventId.toString(),
                DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                DomainEventContracts.FIELD_OCCURRED_AT, Instant.now().toString(),
                DomainEventContracts.FIELD_PRODUCER, "booking-service",
                DomainEventContracts.FIELD_DATA, Map.of(
                        "bookingId", bookingId.toString(),
                        "orderLineId", partLineId.toString(),
                        "claimOperationId", sameOpId,
                        "reason", "BOOKING_TX_FAILED")));
        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                recoveryPayload);

        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(partsClaimOperationRepository.findById(sameOpId).orElseThrow().getStatus()).isEqualTo("RELEASED");
            assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);
        });

        // Replay duplicate recovery event -> no double decrement
        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                recoveryPayload);
        Thread.sleep(300);
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);

        // 4. RC-03: Logical retry reclaims RELEASED sameOpId with attemptToken "att-2"; stale "att-1" recovery is fenced
        var retryClaim = service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("it-rec-buyer").targetDeviceId(targetDeviceId)
                .quantity(1).bookingId(bookingId).claimOperationId(sameOpId)
                .expectedProductId(partId).attemptToken("att-2").build());
        assertThat(retryClaim.claimed()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        UUID staleEventId = UUID.randomUUID();
        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                objectMapper.writeValueAsString(Map.of(
                        DomainEventContracts.FIELD_EVENT_ID, staleEventId.toString(),
                        DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                        DomainEventContracts.FIELD_OCCURRED_AT, Instant.now().toString(),
                        DomainEventContracts.FIELD_PRODUCER, "booking-service",
                        DomainEventContracts.FIELD_DATA, Map.of(
                                "bookingId", bookingId.toString(),
                                "orderLineId", partLineId.toString(),
                                "claimOperationId", sameOpId,
                                "attemptToken", "att-1",
                                "reason", "BOOKING_TX_FAILED"))));
        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(processedEventRepository.existsById(staleEventId)).isTrue());
        assertThat(partsClaimOperationRepository.findById(sameOpId).orElseThrow().getStatus()).isEqualTo("CLAIMED");
        assertThat(partsClaimOperationRepository.findById(sameOpId).orElseThrow().getLastAttemptToken()).isEqualTo("att-2");
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        // 5. RC-02: Unknown operation recovery fails transiently -> routes to DLQ without being marked processed,
        // and once the claim commits later, replaying that exact eventId releases cleanly!
        String lateOpId = "pu:" + UUID.randomUUID();
        UUID lateRecoveryEventId = UUID.randomUUID();
        String latePayload = objectMapper.writeValueAsString(Map.of(
                DomainEventContracts.FIELD_EVENT_ID, lateRecoveryEventId.toString(),
                DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                DomainEventContracts.FIELD_OCCURRED_AT, Instant.now().toString(),
                DomainEventContracts.FIELD_PRODUCER, "booking-service",
                DomainEventContracts.FIELD_DATA, Map.of(
                        "bookingId", bookingId.toString(),
                        "orderLineId", partLineId.toString(),
                        "claimOperationId", lateOpId,
                        "attemptToken", "att-late-1",
                        "reason", "BOOKING_TX_FAILED")));
        service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId(sameOpId)
                .reason("CLEANUP").expectedAttemptToken("att-2").build());
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);

        String recoveryDlq = DomainEventContracts.dlqName(CommercePartsClaimRecoveryConsumer.QUEUE);
        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                latePayload);
        Message dlqMsg = rabbitTemplate.receive(recoveryDlq, 10_000);
        assertThat(dlqMsg).isNotNull();
        assertThat(new String(dlqMsg.getBody())).contains(lateOpId);
        assertThat(processedEventRepository.existsById(lateRecoveryEventId)).isFalse();

        // Commit the delayed claim and replay the DLQ event -> recovery succeeds now!
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("it-rec-buyer").targetDeviceId(targetDeviceId)
                .quantity(1).bookingId(bookingId).claimOperationId(lateOpId)
                .expectedProductId(partId).attemptToken("att-late-1").build()).claimed()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);
        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                new String(dlqMsg.getBody()));
        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(processedEventRepository.existsById(lateRecoveryEventId)).isTrue();
            assertThat(partsClaimOperationRepository.findById(lateOpId).orElseThrow().getStatus()).isEqualTo("RELEASED");
            assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);
        });

        // Malformed recovery payload goes straight to DLQ without marking processed
        UUID invalidEventId = UUID.randomUUID();
        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                objectMapper.writeValueAsString(Map.of(
                        DomainEventContracts.FIELD_EVENT_ID, invalidEventId.toString(),
                        DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                        DomainEventContracts.FIELD_OCCURRED_AT, Instant.now().toString(),
                        DomainEventContracts.FIELD_DATA, Map.of("claimOperationId", lateOpId))));
        Message invalidDlqMsg = rabbitTemplate.receive(recoveryDlq, 10_000);
        assertThat(invalidDlqMsg).isNotNull();
        assertThat(new String(invalidDlqMsg.getBody())).contains(invalidEventId.toString());
        assertThat(processedEventRepository.existsById(invalidEventId)).isFalse();

        // 6. RC-01: Concurrent claim + release contention on same OrderLine & ClaimOperation -> zero PostgreSQL deadlocks
        var lockPool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch contentionGate = new CountDownLatch(1);
            List<Future<Void>> contentionFutures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                contentionFutures.add(lockPool.submit(() -> {
                    contentionGate.await();
                    service.claimPartsOrderLine(ClaimPartsCommand.builder()
                            .orderLineId(partLineId).customerProfileId("it-rec-buyer").targetDeviceId(targetDeviceId)
                            .quantity(1).bookingId(bookingId).claimOperationId(lateOpId)
                            .expectedProductId(partId).attemptToken("att-c").build());
                    return null;
                }));
                contentionFutures.add(lockPool.submit(() -> {
                    contentionGate.await();
                    service.releasePartsOrderLine(ReleasePartsCommand.builder()
                            .orderLineId(partLineId).claimOperationId(lateOpId)
                            .reason("CONTENTION_TEST").expectedAttemptToken("att-c").build());
                    return null;
                }));
            }
            contentionGate.countDown();
            for (var f : contentionFutures) {
                f.get(15, TimeUnit.SECONDS);
            }
            var opAfter = partsClaimOperationRepository.findById(lateOpId).orElseThrow();
            int expectedTotal = "CLAIMED".equals(opAfter.getStatus()) ? 2 : 1;
            assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty())
                    .isEqualTo(expectedTotal);
            service.releasePartsOrderLine(ReleasePartsCommand.builder()
                    .orderLineId(partLineId).claimOperationId(lateOpId)
                    .reason("RESET").expectedAttemptToken(opAfter.getLastAttemptToken()).build());
        } finally {
            lockPool.shutdownNow();
        }
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);

        // 7. RC-03 boundary & rolling-upgrade compatibility on real PostgreSQL + RabbitMQ:
        // Ensure late older attempt A never overwrites/releases newer committed attempt B,
        // newer compensation arriving BEFORE its claim is NOT marked resolved until delayed claim commits & replays,
        // and legacy tokenless compensation does NOT release a v1-tokenized claim while still releasing true legacy ops.
        String oooOpId = "pu:" + UUID.randomUUID();
        String tokA = "v1:0000000000000001-aaaaaaaaaaaa";
        String tokB = "v1:0000000000000002-bbbbbbbbbbbb";
        String tokC = "v1:0000000000000003-cccccccccccc";
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("it-rec-buyer").targetDeviceId(targetDeviceId)
                .quantity(1).bookingId(bookingId).claimOperationId(oooOpId)
                .expectedProductId(partId).attemptToken(tokB).build()).claimed()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        // Delayed request A reaches Commerce after B committed -> rejected; tokB preserved
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("it-rec-buyer").targetDeviceId(targetDeviceId)
                .quantity(1).bookingId(bookingId).claimOperationId(oooOpId)
                .expectedProductId(partId).attemptToken(tokA).build()).claimed()).isFalse();
        assertThat(partsClaimOperationRepository.findById(oooOpId).orElseThrow().getLastAttemptToken()).isEqualTo(tokB);

        UUID lateCompAEventId = UUID.randomUUID();
        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                objectMapper.writeValueAsString(Map.of(
                        DomainEventContracts.FIELD_EVENT_ID, lateCompAEventId.toString(),
                        DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                        DomainEventContracts.FIELD_OCCURRED_AT, Instant.now().toString(),
                        DomainEventContracts.FIELD_PRODUCER, "booking-service",
                        DomainEventContracts.FIELD_DATA, Map.of(
                                "bookingId", bookingId.toString(),
                                "orderLineId", partLineId.toString(),
                                "claimOperationId", oooOpId,
                                "attemptToken", tokA,
                                "reason", "BOOKING_TX_FAILED"))));
        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(processedEventRepository.existsById(lateCompAEventId)).isTrue());
        assertThat(partsClaimOperationRepository.findById(oooOpId).orElseThrow().getStatus()).isEqualTo("CLAIMED");
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        // Legacy tokenless AMQP recovery hitting an upgraded v1-tokenized claim must NOT release it
        UUID legacyOnTokenizedEventId = UUID.randomUUID();
        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                objectMapper.writeValueAsString(Map.of(
                        DomainEventContracts.FIELD_EVENT_ID, legacyOnTokenizedEventId.toString(),
                        DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                        DomainEventContracts.FIELD_OCCURRED_AT, Instant.now().toString(),
                        DomainEventContracts.FIELD_PRODUCER, "booking-service",
                        DomainEventContracts.FIELD_DATA, Map.of(
                                "bookingId", bookingId.toString(),
                                "orderLineId", partLineId.toString(),
                                "claimOperationId", oooOpId,
                                "reason", "LEGACY_STALE_RETRY"))));
        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(processedEventRepository.existsById(legacyOnTokenizedEventId)).isTrue());
        assertThat(partsClaimOperationRepository.findById(oooOpId).orElseThrow().getStatus()).isEqualTo("CLAIMED");
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        // Release B cleanly, then test Compensation C (tokC > tokB) arriving BEFORE Claim C:
        // it must retry -> DLQ WITHOUT marking processedEventId, and once Claim C commits, replay releases C!
        service.releasePartsOrderLine(ReleasePartsCommand.builder()
                .orderLineId(partLineId).claimOperationId(oooOpId).reason("CLEANUP_B").expectedAttemptToken(tokB).build());
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);

        UUID earlyCompCEventId = UUID.randomUUID();
        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                objectMapper.writeValueAsString(Map.of(
                        DomainEventContracts.FIELD_EVENT_ID, earlyCompCEventId.toString(),
                        DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                        DomainEventContracts.FIELD_OCCURRED_AT, Instant.now().toString(),
                        DomainEventContracts.FIELD_PRODUCER, "booking-service",
                        DomainEventContracts.FIELD_DATA, Map.of(
                                "bookingId", bookingId.toString(),
                                "orderLineId", partLineId.toString(),
                                "claimOperationId", oooOpId,
                                "attemptToken", tokC,
                                "reason", "BOOKING_TX_FAILED"))));
        Message earlyCompCDlq = rabbitTemplate.receive(recoveryDlq, 10_000);
        assertThat(earlyCompCDlq).isNotNull();
        assertThat(new String(earlyCompCDlq.getBody())).contains(earlyCompCEventId.toString());
        assertThat(processedEventRepository.existsById(earlyCompCEventId)).isFalse();

        // Delayed Claim C now reaches Commerce and commits; replaying DLQ event releases Claim C cleanly
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("it-rec-buyer").targetDeviceId(targetDeviceId)
                .quantity(1).bookingId(bookingId).claimOperationId(oooOpId)
                .expectedProductId(partId).attemptToken(tokC).build()).claimed()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);
        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                new String(earlyCompCDlq.getBody()));
        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(processedEventRepository.existsById(earlyCompCEventId)).isTrue();
            assertThat(partsClaimOperationRepository.findById(oooOpId).orElseThrow().getStatus()).isEqualTo("RELEASED");
            assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);
        });

        // Legacy tokenless claim + tokenless AMQP recovery message works cleanly on a truly legacy op
        String legacyOpId = "pu:" + UUID.randomUUID();
        assertThat(service.claimPartsOrderLine(ClaimPartsCommand.builder()
                .orderLineId(partLineId).customerProfileId("it-rec-buyer").targetDeviceId(targetDeviceId)
                .quantity(1).bookingId(bookingId).claimOperationId(legacyOpId)
                .expectedProductId(partId).build()).claimed()).isTrue();
        assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(2);

        UUID legacyRecoveryEventId = UUID.randomUUID();
        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                objectMapper.writeValueAsString(Map.of(
                        DomainEventContracts.FIELD_EVENT_ID, legacyRecoveryEventId.toString(),
                        DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                        DomainEventContracts.FIELD_OCCURRED_AT, Instant.now().toString(),
                        DomainEventContracts.FIELD_PRODUCER, "booking-service",
                        DomainEventContracts.FIELD_DATA, Map.of(
                                "bookingId", bookingId.toString(),
                                "orderLineId", partLineId.toString(),
                                "claimOperationId", legacyOpId,
                                "reason", "LEGACY_TX_FAILED"))));
        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(processedEventRepository.existsById(legacyRecoveryEventId)).isTrue();
            assertThat(partsClaimOperationRepository.findById(legacyOpId).orElseThrow().getStatus()).isEqualTo("RELEASED");
            assertThat(orderLineRepository.findById(partLineId).orElseThrow().getPartsConsumedQty()).isEqualTo(1);
        });

        // Malformed JSON poison message is rejected directly to DLQ without wasting retries or marking processed
        rabbitTemplate.convertAndSend(
                DomainEventContracts.EXCHANGE,
                DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY,
                "{invalid-json-payload");
        Message malformedDlq = rabbitTemplate.receive(recoveryDlq, 10_000);
        assertThat(malformedDlq).isNotNull();
        assertThat(new String(malformedDlq.getBody())).isEqualTo("{invalid-json-payload");
    }
}
