package com.homecare.provider.entity;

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
@Table(name = "technician_allocations")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TechnicianAllocation {

    @Id
    private UUID id;

    @Column(name = "intent_id", nullable = false, unique = true)
    private String intentId;

    @Column(name = "operation_id")
    private UUID operationId;

    @Column(name = "booking_id", nullable = false)
    private UUID bookingId;

    @Column(name = "technician_id", nullable = false)
    private UUID technicianId;

    @Column(name = "provider_id", nullable = false)
    private UUID providerId;

    @Column(name = "service_id")
    private UUID serviceId;

    @Column(name = "service_category", length = 100)
    private String serviceCategory;

    @Column(name = "service_area_code", length = 100)
    private String serviceAreaCode;

    @Column(name = "starts_at", nullable = false)
    private Instant startsAt;

    @Column(name = "ends_at", nullable = false)
    private Instant endsAt;

    @Column(name = "effective_starts_at")
    private Instant effectiveStartsAt;

    @Column(name = "effective_ends_at")
    private Instant effectiveEndsAt;

    @Column(nullable = false)
    private String status;

    @Column(name = "assignment_status", nullable = false, length = 32)
    @Builder.Default
    private String assignmentStatus = "COMMITTED";

    @Column(nullable = false)
    @Builder.Default
    private long generation = 1L;

    @Column(name = "offer_expires_at")
    private Instant offerExpiresAt;

    @Column(name = "committed_at")
    private Instant committedAt;

    @Column(name = "updated_at")
    private Instant updatedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
}
