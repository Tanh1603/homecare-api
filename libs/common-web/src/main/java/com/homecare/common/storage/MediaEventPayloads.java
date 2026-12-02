package com.homecare.common.storage;

import com.homecare.common.event.DomainEventContracts;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Helpers for constructing canonical media lifecycle outbox envelopes and extracting mediaIds from legacy refs.
 */
public final class MediaEventPayloads {

    private static final Pattern MEDIA_ID_REF_PATTERN = Pattern.compile(
            "\"(?:mediaId|uploadId)\"\\s*:\\s*\"([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\"");

    private MediaEventPayloads() {
    }

    public static Map<String, Object> mediaAttachedEnvelope(
            UUID eventId,
            UUID reservationId,
            List<UUID> mediaIds,
            String producer,
            String ownerEntityType,
            String ownerEntityId,
            List<UUID> replacedMediaIds,
            Instant occurredAt) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reservationId", reservationId.toString());
        data.put("mediaIds", mediaIds.stream().map(UUID::toString).toList());
        data.put("ownerService", producer);
        data.put("ownerEntityType", ownerEntityType);
        data.put("ownerEntityId", ownerEntityId);
        if (replacedMediaIds != null && !replacedMediaIds.isEmpty()) {
            data.put("replacedMediaIds", replacedMediaIds.stream().map(UUID::toString).toList());
        }
        return wrapEnvelope(eventId, DomainEventContracts.MEDIA_ATTACHED, producer, occurredAt, data);
    }

    public static Map<String, Object> wrapEnvelope(
            UUID eventId,
            String eventType,
            String producer,
            Instant occurredAt,
            Map<String, Object> data) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(DomainEventContracts.FIELD_EVENT_ID, eventId.toString());
        envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, eventType);
        envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, occurredAt.toString());
        envelope.put(DomainEventContracts.FIELD_PRODUCER, producer);
        envelope.put(DomainEventContracts.FIELD_DATA, data);
        return envelope;
    }

    public static List<UUID> extractMediaIdsFromRefs(String rawRefs) {
        if (rawRefs == null || rawRefs.isBlank()) {
            return List.of();
        }
        Set<UUID> ids = new LinkedHashSet<>();
        Matcher matcher = MEDIA_ID_REF_PATTERN.matcher(rawRefs);
        while (matcher.find()) {
            ids.add(UUID.fromString(matcher.group(1)));
        }
        return new ArrayList<>(ids);
    }
}
