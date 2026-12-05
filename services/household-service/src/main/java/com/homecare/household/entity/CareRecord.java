package com.homecare.household.entity;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

@Entity
@EntityListeners(AuditingEntityListener.class)
@Table(name = "care_records", uniqueConstraints = @UniqueConstraint(
        name = "uq_care_record_booking_kind", columnNames = {"booking_id", "kind"}))
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CareRecord {

    @Id
    private UUID id;

    @Column(name = "device_id", nullable = false)
    private UUID deviceId;

    @Column(name = "owner_profile_id", nullable = false, length = 255)
    private String ownerProfileId;

    @Column(nullable = false)
    private String kind;

    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;

    private String title;

    @Column(length = 2000)
    private String notes;

    @Column(name = "booking_id")
    private UUID bookingId;

    @Column(nullable = false, length = 32)
    @Builder.Default
    private String source = "SELF_REPORTED";

    @Column(name = "self_reported_at")
    private Instant selfReportedAt;

    @Column(name = "self_reported_next_due_on")
    private LocalDate selfReportedNextDueOn;

    @Column(name = "provider_name_snapshot", length = 255)
    private String providerNameSnapshot;

    @Column(name = "service_category_code_snapshot", length = 100)
    private String serviceCategoryCodeSnapshot;

    @Column(name = "service_category_name_snapshot", length = 255)
    private String serviceCategoryNameSnapshot;

    @Column(name = "maintenance_schedule_id")
    private UUID maintenanceScheduleId;

    @Column(name = "schedule_occurrence_due_on")
    private java.time.LocalDate scheduleOccurrenceDueOn;

    @CreatedDate
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
}
