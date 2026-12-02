package com.homecare.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.homecare.common.event.DomainEventContracts;
import com.homecare.media.dto.MediaDtos.InitUploadRequest;
import com.homecare.media.dto.MediaDtos.InitUploadResponse;
import com.homecare.media.entity.MediaAssetEntity.MediaStatus;
import com.homecare.media.repository.MediaAssetRepository;
import com.homecare.media.repository.MediaProcessedEventRepository;
import com.homecare.media.service.MediaLifecycleService;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.sql.DataSource;
import org.awaitility.Awaitility;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
        "grpc.server.port=-1",
        "grpc.server.in-process-name=media-it-grpc",
        "homecare.media.cleanup-enabled=false"
})
@Testcontainers
class MediaLifecyclePostgresIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Container
    @ServiceConnection
    static RabbitMQContainer rabbitmq = new RabbitMQContainer("rabbitmq:3.13-alpine");

    @Autowired
    private MediaLifecycleService lifecycleService;

    @Autowired
    private MediaAssetRepository assetRepository;

    @Autowired
    private MediaProcessedEventRepository processedEventRepository;

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeAll
    static void migrate(@Autowired DataSource dataSource) {
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate();
    }

    @Test
    void processesMediaAttachedEventIdempotentlyOverPostgresAndRabbitMq() throws Exception {
        BufferedImage img = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        byte[] png = out.toByteArray();

        InitUploadResponse init = lifecycleService.initUpload("user-it", new InitUploadRequest(
                "BOOKING_WORK_EVIDENCE", "it.png", "image/png", (long) png.length, null));
        lifecycleService.storeLocalFallbackObject(init.bucket(), init.objectKey(), png);
        lifecycleService.confirmUpload(init.mediaId(), "user-it");

        UUID reservationId = UUID.randomUUID();
        lifecycleService.reserveMedia(reservationId, List.of(init.mediaId()), "user-it", null,
                "BOOKING_WORK_EVIDENCE", "booking-service", "WORK_UPDATE", "wu-it");

        UUID eventId = UUID.randomUUID();
        String payload = objectMapper.writeValueAsString(Map.of(
                DomainEventContracts.FIELD_EVENT_ID, eventId.toString(),
                DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.MEDIA_ATTACHED,
                DomainEventContracts.FIELD_OCCURRED_AT, Instant.now().toString(),
                DomainEventContracts.FIELD_PRODUCER, "booking-service",
                DomainEventContracts.FIELD_DATA, Map.of(
                        "reservationId", reservationId.toString(),
                        "mediaIds", List.of(init.mediaId().toString()),
                        "ownerService", "booking-service",
                        "ownerEntityType", "WORK_UPDATE",
                        "ownerEntityId", "wu-it")));

        rabbitTemplate.convertAndSend(DomainEventContracts.EXCHANGE, DomainEventContracts.MEDIA_ATTACHED, payload);
        // Send duplicate eventId to prove idempotent deduplication
        rabbitTemplate.convertAndSend(DomainEventContracts.EXCHANGE, DomainEventContracts.MEDIA_ATTACHED, payload);

        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(assetRepository.findById(init.mediaId()).orElseThrow().getStatus())
                    .isEqualTo(MediaStatus.ATTACHED);
            assertThat(processedEventRepository.existsById(eventId)).isTrue();
        });
    }
}
