package com.homecare.provider.organization.dto;

import java.time.Instant;
import java.util.UUID;

import com.homecare.provider.organization.entity.LegalEntityType;
import com.homecare.provider.organization.entity.OrgRole;
import com.homecare.provider.organization.entity.OrganizationStatus;
import com.homecare.provider.organization.entity.OrganizationType;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.NoArgsConstructor;
import com.homecare.provider.organization.entity.OrganizationAppealEntity;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class OrganizationDtos {

    @Builder
    public record RegisterOrganizationRequest(
            @NotBlank String name,
            @NotNull OrganizationType type,
            @NotNull LegalEntityType legalEntityType,
            String taxCode,
            @NotBlank String phone,
            @NotBlank String city,
            String address,
            String description,
            @NotBlank String identityEvidenceRefs) {}

    public record ResubmitOrganizationRequest(
            @NotBlank @Size(max = 255) String name,
            @NotNull LegalEntityType legalEntityType,
            String taxCode,
            @NotBlank @Size(max = 50) String phone,
            @NotBlank @Size(max = 120) String city,
            @Size(max = 500) String address,
            @Size(max = 1500) String description,
            @NotBlank String identityEvidenceRefs) {
    }

    public record UpdateOrganizationRequest(
            @Pattern(regexp = ".*\\S.*", message = "name must not be blank") @Size(max = 255) String name,
            @Pattern(regexp = ".*\\S.*", message = "phone must not be blank") @Size(max = 50) String phone,
            @Pattern(regexp = ".*\\S.*", message = "city must not be blank") @Size(max = 120) String city,
            @Size(max = 500) String address,
            @Size(max = 1500) String description) {
    }

    public record UpgradeLegalEntityRequest(
            @NotNull LegalEntityType targetLegalEntityType,
            @NotBlank String taxCode,
            @NotBlank String identityEvidenceRefs) {
    }

    public record UpgradeOrganizationTypeRequest(
            @NotNull OrganizationType targetType) {
    }

    public record SubmitAppealRequest(
            @NotNull UUID enforcementId,
            @NotBlank String appealReason,
            String evidenceRefs) {
    }

    @Builder
    public record OrganizationResponse(
            UUID id,
            String name,
            OrganizationType type,
            LegalEntityType legalEntityType,
            OrganizationStatus status,
            String rejectReason,
            int resubmitCount,
            boolean identityVerified,
            Instant identityVerifiedAt,
            String identityEvidenceRefs,
            LegalEntityType pendingLegalEntityUpgrade,
            OrganizationType pendingTypeUpgrade,
            String taxCode,
            String phone,
            String city,
            String address,
            String description,
            String ownerUserId,
            Long version,
            Instant createdAt,
            Instant updatedAt) {}

    public record PresignEvidenceUploadRequest(
            @NotBlank @Size(max = 255) String fileName,
            @NotBlank @Size(max = 120) String contentType,
            @Size(max = 80) String documentType) {
    }

    public record PresignedEvidenceUploadResponse(
            String uploadUrl,
            String bucket,
            String objectKey,
            String token,
            int expiresInSeconds,
            String method,
            boolean localFallback) {
    }

    public record MyOrganizationMembershipResponse(
            UUID organizationId,
            String organizationName,
            OrganizationType type,
            LegalEntityType legalEntityType,
            OrganizationStatus organizationStatus,
            String rejectReason,
            OrgRole role,
            String memberStatus,
            Instant joinedAt) {}

    public record AddMemberRequest(
            @NotBlank String userId,
            @NotNull OrgRole role) {
    }

    public record UpdateMemberRoleRequest(
            @NotNull OrgRole role) {
    }

    public record OrganizationMemberResponse(
            UUID id,
            UUID organizationId,
            String userId,
            String fullName,
            String email,
            OrgRole role,
            String status,
            Instant joinedAt) {}

    public record RejectOrganizationRequest(
            @NotBlank String reason) {
    }

    public record SanctionOrganizationRequest(
            @NotBlank String reason,
            String evidenceRefs,
            Boolean safetyInterventionFlag) {
    }

    public record ResolveAppealRequest(
            boolean approved,
            String reviewNote,
            OrganizationStatus targetStatus) {
    }

    public record AdminUserResponse(
            String id,
            String fullName,
            String email,
            String role,
            String status,
            Instant createdAt) {
    }

    public record OrganizationAppealResponse(
            UUID id,
            UUID organizationId,
            UUID enforcementId,
            int attemptNumber,
            String appealReason,
            String evidenceRefs,
            String submittedBy,
            Instant submittedAt,
            Instant slaDueAt,
            String status,
            String reviewedByAdmin,
            String reviewNote,
            Instant reviewedAt) {
        public static OrganizationAppealResponse from(
                OrganizationAppealEntity e) {
            return new OrganizationAppealResponse(
                    e.getId(), e.getOrganizationId(), e.getEnforcementId(), e.getAttemptNumber(),
                    e.getAppealReason(), e.getEvidenceRefs(), e.getSubmittedBy(), e.getSubmittedAt(),
                    e.getSlaDueAt(), e.getStatus(), e.getReviewedByAdmin(), e.getReviewNote(), e.getReviewedAt());
        }
    }

    public record CreateInstallAffiliationRequest(
            @NotNull UUID serviceOrgId) {
    }

    public record InstallAffiliationResponse(
            UUID id,
            UUID merchantOrgId,
            UUID serviceOrgId,
            String status,
            Instant createdAt,
            Instant approvedAt) {
    }
}
