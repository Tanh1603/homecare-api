package com.homecare.media.messaging;

import com.homecare.common.event.DomainEventContracts;
import com.homecare.media.service.MediaLifecycleService;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
public class MediaLifecycleEventConsumer {

    public static final String QUEUE = "media.lifecycle.events";
    private static final Logger log = LoggerFactory.getLogger(MediaLifecycleEventConsumer.class);

    private final MediaLifecycleService lifecycleService;
    private final ObjectMapper objectMapper;

    @RabbitListener(queues = QUEUE)
    public void onMessage(Message message) throws Exception {
        JsonNode root = objectMapper.readTree(message.getBody());
        UUID eventId = parseUuidOrNull(root.get(DomainEventContracts.FIELD_EVENT_ID));
        String eventType = textOrNull(root.get(DomainEventContracts.FIELD_EVENT_TYPE));
        JsonNode data = root.get(DomainEventContracts.FIELD_DATA);
        if (data == null || data.isNull()) {
            data = root;
        }

        UUID reservationId = parseUuidOrNull(data.get("reservationId"));
        List<UUID> mediaIds = parseUuidList(data.get("mediaIds"));
        String ownerService = textOrNull(data.get("ownerService"));
        String ownerEntityType = textOrNull(data.get("ownerEntityType"));
        String ownerEntityId = textOrNull(data.get("ownerEntityId"));
        List<UUID> replacedMediaIds = parseUuidList(data.get("replacedMediaIds"));

        switch (eventType == null ? "" : eventType) {
            case DomainEventContracts.MEDIA_ATTACHED -> lifecycleService.finalizeAttachment(
                    eventId, eventType, reservationId, mediaIds,
                    ownerService, ownerEntityType, ownerEntityId, replacedMediaIds);
            case DomainEventContracts.MEDIA_RESERVATION_ABORTED -> lifecycleService.abortReservation(
                    eventId, eventType, reservationId, mediaIds);
            case DomainEventContracts.MEDIA_DETACHED -> lifecycleService.releaseMedia(
                    eventId, eventType, mediaIds, ownerService, ownerEntityType, ownerEntityId);
            default -> log.debug("Ignoring unknown media lifecycle eventType={}", eventType);
        }
    }

    private static UUID parseUuidOrNull(JsonNode node) {
        String text = textOrNull(node);
        return text == null ? null : UUID.fromString(text);
    }

    private static List<UUID> parseUuidList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<UUID> ids = new ArrayList<>();
        for (JsonNode item : node) {
            String raw = textOrNull(item);
            if (raw != null) {
                ids.add(UUID.fromString(raw));
            }
        }
        return ids;
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull() || !node.isString()) {
            return null;
        }
        String val = node.asString();
        return val.isBlank() ? null : val.trim();
    }
}
