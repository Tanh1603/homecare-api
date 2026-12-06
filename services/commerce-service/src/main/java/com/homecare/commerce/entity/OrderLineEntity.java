package com.homecare.commerce.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "order_lines")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OrderLineEntity {

    @Id
    private UUID id;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Column(name = "product_id", nullable = false)
    private UUID productId;

    @Column(name = "target_device_id")
    private UUID targetDeviceId;

    @Column(name = "product_name", nullable = false)
    private String productName;

    @Column(nullable = false)
    private int quantity;

    @Column(name = "unit_price", nullable = false)
    private long unitPrice;

    @Column(name = "line_total", nullable = false)
    private long lineTotal;

    @Column(name = "fulfillment_status", nullable = false)
    private String fulfillmentStatus;

    @Column(name = "delivered_quantity", nullable = false)
    @Builder.Default
    private int deliveredQuantity = 0;

    @Column(name = "delivered_unit_keys", columnDefinition = "text")
    private String deliveredUnitKeys;

    @Column(name = "compatibility_status", length = 32)
    private String compatibilityStatus;

    @Column(name = "compatibility_acknowledged", nullable = false)
    @Builder.Default
    private boolean compatibilityAcknowledged = false;

    @Column(name = "parts_consumed_qty", nullable = false)
    @Builder.Default
    private int partsConsumedQty = 0;

    @Column(name = "delivered_at")
    private Instant deliveredAt;
}
