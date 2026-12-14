package com.homecare.household.entity;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "warranty_refund_receipts")
@Getter
public class WarrantyRefundReceipt {
    @Id
    @Column(name = "order_line_id")
    private UUID orderLineId;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Setter
    @Column(name = "refund_state", columnDefinition = "text")
    private String refundState;
}
