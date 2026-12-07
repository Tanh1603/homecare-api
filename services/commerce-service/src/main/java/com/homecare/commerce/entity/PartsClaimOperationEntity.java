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
@Table(name = "parts_claim_operations")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PartsClaimOperationEntity {

    @Id
    @Column(name = "operation_id", nullable = false, length = 128)
    private String operationId;

    @Column(name = "order_line_id", nullable = false)
    private UUID orderLineId;

    @Column(name = "booking_id")
    private UUID bookingId;

    @Column(name = "target_device_id")
    private UUID targetDeviceId;

    @Column(nullable = false)
    private int quantity;

    @Column(nullable = false, length = 24)
    private String status;

    @Column(name = "last_attempt_token", length = 64)
    private String lastAttemptToken;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
}
