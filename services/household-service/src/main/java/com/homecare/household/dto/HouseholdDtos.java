package com.homecare.household.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonSetter;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class HouseholdDtos {

    public record CreateHouseholdRequest(
            @NotBlank String name,
            String address,
            String timezone,
            UUID defaultServiceAddressId) {
        public CreateHouseholdRequest(String name, String address, String timezone) {
            this(name, address, timezone, null);
        }
    }

    @Getter
    @Setter
    @NoArgsConstructor
    public static class UpdateHouseholdRequest {
        private String name;
        private String address;
        private String timezone;
        private UUID defaultServiceAddressId;
        private boolean defaultServiceAddressIdProvided;

        public UpdateHouseholdRequest(String name, String address, String timezone) {
            this.name = name;
            this.address = address;
            this.timezone = timezone;
        }

        @JsonSetter("defaultServiceAddressId")
        public void setDefaultServiceAddressId(UUID defaultServiceAddressId) {
            this.defaultServiceAddressId = defaultServiceAddressId;
            this.defaultServiceAddressIdProvided = true;
        }
    }

    public record HouseholdResponse(
            UUID id,
            String ownerProfileId,
            String name,
            String address,
            String timezone,
            UUID defaultServiceAddressId,
            Instant createdAt,
            Instant updatedAt) {}

    @Builder
    public record CreateDeviceRequest(
            UUID householdId,
            @NotBlank String name,
            @JsonAlias({"type", "deviceType"}) @NotBlank String deviceType,
            @NotBlank String brand,
            String model,
            String serialNumber,
            LocalDate purchaseDate,
            Map<String, Object> specs) {}

    @Builder
    public record UpdateDeviceRequest(
            String name,
            @JsonAlias({"type", "deviceType"}) String deviceType,
            String brand,
            String model,
            String serialNumber,
            LocalDate purchaseDate,
            String status,
            Map<String, Object> specs,
            Boolean clearSpecs) {}

    public record RegisterSerialRequest(@NotBlank String serialNumber) {
    }

    @Builder
    public record DeviceResponse(
            UUID id,
            UUID householdId,
            String ownerProfileId,
            String name,
            String deviceType,
            String type,
            String brand,
            String model,
            String serialNumber,
            LocalDate purchaseDate,
            String status,
            String originSource,
            Instant archivedAt,
            Long version,
            Instant createdAt,
            Instant updatedAt,
            Map<String, Object> specs) {}

    public record DeviceRemovalResponse(
            String outcome,
            DeviceResponse device) {
    }

    @Builder
    public record CreateWarrantyRequest(
            @NotBlank String providerName,
            @JsonAlias({"startsOn", "startDate"}) @NotNull LocalDate startsOn,
            @JsonAlias({"endsOn", "endDate"}) @NotNull LocalDate endsOn,
            @JsonAlias({"notes", "coverageSummary"}) String notes,
            String documentUrl,
            UUID organizationId) {}

    public record UpdateWarrantyRequest(
            String providerName,
            @JsonAlias({"startsOn", "startDate"}) LocalDate startsOn,
            @JsonAlias({"endsOn", "endDate"}) LocalDate endsOn,
            @JsonAlias({"notes", "coverageSummary"}) String notes,
            String documentUrl,
            String status) {
    }

    public record AttachWarrantyEvidenceRequest(
            String evidenceRef,
            UUID evidenceMediaId) {
        public AttachWarrantyEvidenceRequest(String evidenceRef) {
            this(evidenceRef, null);
        }
    }

    public record AdminVerifyWarrantyRequest(
            @NotBlank String verificationStatus,
            String note) {
    }

    @Builder
    public record WarrantyResponse(
            UUID id,
            UUID deviceId,
            UUID organizationId,
            UUID orderId,
            UUID orderLineId,
            UUID productId,
            String source,
            String providerName,
            String ownerName,
            LocalDate startsOn,
            LocalDate startDate,
            LocalDate endsOn,
            LocalDate endDate,
            String notes,
            String coverageSummary,
            String documentUrl,
            String status,
            String manufacturerRegistrationStatus,
            String triggerEvidenceRef,
            Instant createdAt,
            String warrantyCategory,
            String warrantyIssuer,
            String verificationStatus,
            String validityStatus,
            String authorizationEvidenceRef,
            String verifiedBy,
            Instant verifiedAt,
            String verificationNote,
            Long version,
            UUID authorizationEvidenceMediaId) {}

    @Builder
    public record DeviceLifecycleResponse(
            UUID deviceId,
            UUID householdId,
            String ownerProfileId,
            String name,
            String deviceType,
            String brand,
            String model,
            String serialNumber,
            String installationStatus,
            Instant installationCompletedAt,
            UUID installationBookingId,
            UUID orderId,
            UUID orderLineId,
            String warrantyStatus,
            String warrantySource,
            String manufacturerRegistrationStatus,
            String triggerEvidenceRef,
            List<MaintenanceScheduleResponse> maintenanceSchedule,
            List<CareRecordResponse> careTimeline,
            List<UUID> linkedPartOrders,
            List<WarrantyResponse> warranties) {}

    public record CreateMaintenanceScheduleRequest(
            @NotBlank String title,
            Integer cadenceMonths,
            @NotNull LocalDate dueOn,
            Boolean reminderEnabled,
            Integer reminderLeadTimeDays) {
        public CreateMaintenanceScheduleRequest(String title, Integer cadenceMonths, LocalDate dueOn) {
            this(title, cadenceMonths, dueOn, true, null);
        }
    }

    @Builder
    public record UpdateMaintenanceScheduleRequest(
            String title,
            Integer cadenceMonths,
            LocalDate dueOn,
            String status,
            Boolean reminderEnabled,
            Integer reminderLeadTimeDays) {}

    @Builder
    public record MaintenanceScheduleResponse(
            UUID id,
            UUID deviceId,
            String title,
            Integer cadenceMonths,
            LocalDate dueOn,
            String status,
            boolean reminderEnabled,
            Instant notifiedAt,
            Instant completedAt,
            Instant lastServicedAt,
            Instant lastSkippedAt,
            Instant createdAt,
            short reminderLeadTimeDays,
            LocalDate lastCompletedOccurrenceDueOn) {}

    public record CreateMaintenancePolicyRequest(
            @NotBlank String category,
            String model,
            @NotBlank String title,
            @NotNull Integer cadenceMonths,
            String status,
            LocalDate firstDueOn) {
    }

    public record UpdateMaintenancePolicyRequest(
            String title,
            Integer cadenceMonths,
            String status,
            LocalDate firstDueOn) {
    }

    public record MaintenancePolicyResponse(
            UUID id,
            String category,
            String model,
            String title,
            Integer cadenceMonths,
            Integer policyVersion,
            String status,
            LocalDate firstDueOn,
            Instant createdAt,
            Instant updatedAt) {
    }

    public record CreateCareRecordRequest(
            @JsonAlias({"kind", "careType"}) @NotBlank String kind,
            @JsonAlias({"occurredAt", "performedAt"}) Instant occurredAt,
            String title,
            String notes,
            UUID bookingId) {
    }

    public record UpdateCareRecordRequest(
            @JsonAlias({"kind", "careType"}) String kind,
            @JsonAlias({"occurredAt", "performedAt"}) Instant occurredAt,
            String title,
            String notes) {
    }

    @Builder
    public record CareRecordResponse(
            UUID id,
            UUID deviceId,
            String kind,
            String careType,
            Instant occurredAt,
            Instant performedAt,
            String title,
            String notes,
            UUID bookingId,
            Instant createdAt,
            String source,
            String providerName,
            String serviceCategoryCode,
            String serviceCategoryName,
            UUID maintenanceScheduleId,
            LocalDate scheduleOccurrenceDueOn,
            Instant selfReportedAt) {}

    public record CompleteMaintenanceScheduleRequest(
            @NotBlank String mode,
            boolean confirmed,
            UUID bookingId,
            @NotNull LocalDate occurrenceDueOn) {
    }

    public record MaintenanceCompletionResponse(
            MaintenanceScheduleResponse schedule,
            CareRecordResponse careRecord) {
    }

    @Builder
    public record VerifyDeviceReferenceResponse(
            boolean valid,
            UUID deviceId,
            UUID householdId,
            String deviceType,
            String deviceName,
            String status,
            String brand,
            String model,
            String specsJson) {}

    @Builder
    public record VerifyWarrantyResponse(
            boolean valid,
            boolean expired,
            UUID warrantyId,
            UUID deviceId,
            String deviceType,
            UUID organizationId,
            String providerName,
            LocalDate endsOn,
            String status,
            String warrantyCategory,
            String warrantyIssuer,
            String verificationStatus,
            String referenceSerial) {}
}
