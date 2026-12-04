package com.homecare.commerce.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.homecare.commerce.client.ProviderOrgClient;
import com.homecare.commerce.dto.CommerceDtos.CreateOrderRequest;
import com.homecare.commerce.dto.CommerceDtos.OrderLineRequest;
import com.homecare.commerce.repository.InventoryRepository;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import java.util.List;
import java.sql.Timestamp;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest
@Testcontainers
class CommerceTenantIsolationPostgresIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Autowired
    CommerceDomainService service;

    @Autowired
    InventoryRepository inventoryRepository;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @MockitoBean
    ProviderOrgClient providerOrgClient;

    @Test
    void isolatesBuyerOrdersAndPaginationCountsOnPostgres() {
        UUID product = CommerceDataInitializer.PRODUCT_AC_FILTER_ID;
        var order = service.createOrder("pg-buyer-1", new CreateOrderRequest(List.of(new OrderLineRequest(product, 1)), "Addr 1"));
        service.createOrder("pg-buyer-2", new CreateOrderRequest(List.of(new OrderLineRequest(product, 1)), "Addr 2"));

        assertThat(order.createdAt().plusNanos(500).truncatedTo(ChronoUnit.MICROS)).isEqualTo(
                jdbcTemplate.queryForObject("SELECT created_at FROM orders WHERE id = ?",
                        Timestamp.class, order.id()).toInstant());
        var inventory = inventoryRepository.findByProductId(product).orElseThrow();
        inventory.setAvailableQty(inventory.getAvailableQty() + 1);
        var savedInventory = inventoryRepository.saveAndFlush(inventory);
        assertThat(savedInventory.getUpdatedAt().plusNanos(500).truncatedTo(ChronoUnit.MICROS)).isEqualTo(
                jdbcTemplate.queryForObject("SELECT updated_at FROM inventories WHERE id = ?",
                        Timestamp.class, inventory.getId()).toInstant());

        ActorContext buyer1 = new ActorContext("pg-buyer-1", AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_CUSTOMER), Set.of(), Set.of(), Set.of());
        var page = service.ordersPage(buyer1, null, null, null, 1, 20);
        assertThat(page.items()).hasSize(1);
        assertThat(page.pagination().totalItems()).isEqualTo(1);
    }
}
