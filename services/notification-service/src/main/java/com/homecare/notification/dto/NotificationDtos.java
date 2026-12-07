package com.homecare.notification.dto;

import java.time.Instant;
import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class NotificationDtos {

    public record NotificationResponse(
            UUID id,
            String recipientId,
            String eventType,
            String title,
            String body,
            String deeplink,
            boolean read,
            Instant readAt,
            Instant createdAt) {
    }

    public record RegisterDeviceRequest(
            @NotBlank String platform,
            @NotBlank String pushToken) {
    }

    public record DeviceRegistrationResponse(
            UUID id,
            String recipientId,
            String platform,
            String pushToken,
            boolean active,
            Instant createdAt) {
    }
}
