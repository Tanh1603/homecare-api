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
@Table(
        name = "maintenance_schedules",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_maintenance_schedules_owner_device_idem",
                columnNames = {"owner_profile_id", "device_id", "idempotency_key"}
        )
)
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MaintenanceSchedule {

    @Id
    private UUID id;

    @Column(name = "device_id", nullable = false)
    private UUID deviceId;

    @Column(name = "owner_profile_id", nullable = false, length = 255)
    private String ownerProfileId;

    @Column(nullable = false)
    private String title;

    @Column(name = "cadence_months")
    private Integer cadenceMonths;

    @Column(name = "policy_version")
    private Integer policyVersion;

    @Column(name = "due_on", nullable = false)
    private LocalDate dueOn;

    @Column(nullable = false)
    private String status;

    @Column(name = "reminder_enabled", nullable = false)
    @Builder.Default
    private boolean reminderEnabled = true;

    @Column(name = "reminder_lead_time_days", nullable = false)
    @Builder.Default
    private short reminderLeadTimeDays = 7;

    @Column(name = "last_completed_occurrence_due_on")
    private LocalDate lastCompletedOccurrenceDueOn;

    @Column(name = "last_skipped_at")
    private Instant lastSkippedAt;

    @Column(name = "notified_at")
    private Instant notifiedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "last_serviced_at")
    private Instant lastServicedAt;

    @CreatedDate
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    @Column(name = "request_fingerprint", length = 64)
    private String requestFingerprint;
}
