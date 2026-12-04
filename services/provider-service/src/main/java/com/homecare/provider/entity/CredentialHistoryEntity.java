package com.homecare.provider.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "credential_history")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CredentialHistoryEntity {

    @Id
    private UUID id;

    @Column(name = "credential_id", nullable = false)
    private UUID credentialId;

    @Enumerated(EnumType.STRING)
    @Column(name = "owner_type", nullable = false, length = 20)
    @Builder.Default
    private CredentialTargetScope ownerType = CredentialTargetScope.ORGANIZATION;

    @Column(name = "owner_id", nullable = false)
    private UUID ownerId;

    @Column(name = "credential_type_id", nullable = false)
    private UUID credentialTypeId;

    @Column(name = "event_type", nullable = false, length = 40)
    private String eventType;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private CredentialStatus status;

    @Column(name = "certificate_number", length = 100)
    private String certificateNumber;

    @Column(name = "issued_by", length = 150)
    private String issuedBy;

    @Column(name = "issued_at")
    private Instant issuedAt;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(length = 500)
    private String reason;

    @Column(name = "actor_id", length = 255)
    private String actorId;

    @Column(name = "documents_json", nullable = false, columnDefinition = "TEXT")
    @Builder.Default
    private String documentsJson = "[]";

    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;
}
