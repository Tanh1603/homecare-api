package com.homecare.booking.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "booking_payments", uniqueConstraints = @UniqueConstraint(columnNames = {"booking_id", "operation_id"}))
public class BookingPaymentEntity {
    @Id
    private UUID id;
    @Column(nullable = false)
    private UUID bookingId;
    private UUID serviceRequestId;
    private UUID quotationId;
    private UUID refundOf;
    @Column(nullable = false)
    private long amount;
    @Column(nullable = false, length = 16)
    private String method;
    @Column(length = 160)
    private String reference;
    @Column(nullable = false)
    private String confirmedBy;
    @Column(nullable = false)
    private Instant confirmedAt;
    @Column(nullable = false)
    private UUID operationId;
}
