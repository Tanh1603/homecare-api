package com.homecare.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.media.dto.MediaDtos.InitUploadRequest;
import com.homecare.media.dto.MediaDtos.InitUploadResponse;
import com.homecare.media.entity.MediaAssetEntity.MediaStatus;
import com.homecare.media.repository.MediaAssetRepository;
import com.homecare.media.repository.MediaProcessedEventRepository;
import com.homecare.media.service.MediaLifecycleService;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
import org.springframework.jdbc.core.JdbcTemplate;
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

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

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
                "PRIVATE_IMAGE", "it.png", "image/png", (long) png.length, null));
        lifecycleService.storeLocalFallbackObject(init.bucket(), init.objectKey(), png);
        var confirmed = lifecycleService.confirmUpload(init.mediaId(), "user-it");
        Instant createdAt = jdbcTemplate.queryForObject(
                "SELECT created_at FROM media_assets WHERE id = ?", Timestamp.class, init.mediaId()).toInstant();
        assertThat(confirmed.createdAt().plusNanos(500).truncatedTo(ChronoUnit.MICROS)).isEqualTo(createdAt);
        assertThat(confirmed.updatedAt().plusNanos(500).truncatedTo(ChronoUnit.MICROS)).isEqualTo(
                jdbcTemplate.queryForObject("SELECT updated_at FROM media_assets WHERE id = ?",
                        Timestamp.class, init.mediaId()).toInstant());

        UUID reservationId = UUID.randomUUID();
        lifecycleService.reserveMedia(reservationId, List.of(init.mediaId()), "user-it", null,
                "PRIVATE_IMAGE", "booking-service", "WORK_UPDATE", "wu-it");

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
        assertThatThrownBy(() -> lifecycleService.getMetadata(init.mediaId(), "user-it", false))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode())
                        .isEqualTo(CommonErrorCode.RESOURCE_FORBIDDEN.name()));
        var attached = lifecycleService.getMetadata(init.mediaId(), "admin-it", true);
        assertThat(attached.createdAt().plusNanos(500).truncatedTo(ChronoUnit.MICROS)).isEqualTo(createdAt);
        assertThat(attached.updatedAt().plusNanos(500).truncatedTo(ChronoUnit.MICROS)).isEqualTo(
                jdbcTemplate.queryForObject("SELECT updated_at FROM media_assets WHERE id = ?",
                        Timestamp.class, init.mediaId()).toInstant());
    }

    @Test
    void reservationEnforcesUploaderAndPurposeAndRollbackRestoresVerifiedMedia() throws Exception {
        BufferedImage img = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        byte[] png = out.toByteArray();

        InitUploadResponse init = lifecycleService.initUpload("media-owner-it", new InitUploadRequest(
                "PRIVATE_IMAGE", "booking-issue.png", "image/png", (long) png.length, null));
        lifecycleService.storeLocalFallbackObject(init.bucket(), init.objectKey(), png);
        lifecycleService.confirmUpload(init.mediaId(), "media-owner-it");

        assertThatThrownBy(() -> lifecycleService.reserveMedia(UUID.randomUUID(), List.of(init.mediaId()),
                "different-user-it", null, "PRIVATE_IMAGE", "booking-service", "BOOKING", "booking-owner-it"))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode())
                        .isEqualTo(CommonErrorCode.RESOURCE_FORBIDDEN.name()));
        assertThatThrownBy(() -> lifecycleService.reserveMedia(UUID.randomUUID(), List.of(init.mediaId()),
                "media-owner-it", null, "PRIVATE_EVIDENCE", "booking-service", "BOOKING", "booking-owner-it"))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode())
                        .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name()));

        var verified = assetRepository.findById(init.mediaId()).orElseThrow();
        assertThat(verified.getStatus()).isEqualTo(MediaStatus.VERIFIED);
        assertThat(verified.getReservationId()).isNull();
        assertThat(verified.getOwnerService()).isNull();

        UUID reservationId = UUID.randomUUID();
        lifecycleService.reserveMedia(reservationId, List.of(init.mediaId()), "media-owner-it", null,
                "PRIVATE_IMAGE", "booking-service", "BOOKING", "booking-owner-it");
        assertThat(assetRepository.findById(init.mediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaStatus.RESERVED);

        assertThat(lifecycleService.abortReservation(null, null, reservationId, List.of(init.mediaId()))).isEqualTo(1);
        var rolledBack = assetRepository.findById(init.mediaId()).orElseThrow();
        assertThat(rolledBack.getStatus()).isEqualTo(MediaStatus.VERIFIED);
        assertThat(rolledBack.getReservationId()).isNull();
        assertThat(rolledBack.getOwnerService()).isNull();
        assertThat(rolledBack.getOwnerEntityId()).isNull();
    }

    @Test
    void upgradesLegacyV2DatabaseWithHistoricalMediaToV3PreservingIdsOwnershipAndStates() throws Exception {
        String schema = "legacy_upgrade_test";
        Flyway.configure()
                .dataSource(dataSource)
                .schemas(schema)
                .createSchemas(true)
                .locations("classpath:db/migration")
                .target("2")
                .load()
                .migrate();

        UUID legalId = UUID.randomUUID();
        UUID disputeId = UUID.randomUUID();
        UUID disputeResId = UUID.randomUUID();
        UUID workId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID logoId = UUID.randomUUID();
        UUID orgId = UUID.randomUUID();

        try (var conn = dataSource.getConnection();
                var stmt = conn.prepareStatement("""
                        INSERT INTO legacy_upgrade_test.media_assets (
                            id, uploader_user_id, organization_id, purpose, visibility, immutable, status,
                            bucket, object_key, public_url, original_file_name, declared_content_type,
                            reservation_id, owner_service, owner_entity_type, owner_entity_id,
                            upload_url_expires_at, expires_at, created_at, updated_at, version
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), NOW() + INTERVAL '1 day', NOW(), NOW(), 0)
                        """)) {
            insertLegacyRow(stmt, legalId, "u-1", orgId, "ORG_LEGAL_EVIDENCE", "PRIVATE", true, "ATTACHED",
                    "organization-evidence", "org_legal_evidence/u-1/doc.pdf", null, "doc.pdf", "application/pdf",
                    null, "provider-service", "ORGANIZATION", orgId.toString());
            insertLegacyRow(stmt, disputeId, "u-2", orgId, "DISPUTE_EVIDENCE", "PRIVATE", true, "RESERVED",
                    "booking-work-evidence", "dispute_evidence/u-2/ev.pdf", null, "ev.pdf", "application/pdf",
                    disputeResId, "booking-service", "DISPUTE", "disp-1");
            insertLegacyRow(stmt, workId, "tech-1", orgId, "BOOKING_WORK_EVIDENCE", "PRIVATE", true, "ATTACHED",
                    "booking-work-evidence", "booking_work_evidence/tech-1/w.jpg", null, "w.jpg", "image/jpeg",
                    null, "booking-service", "WORK_UPDATE", "wu-1");
            insertLegacyRow(stmt, productId, "seller-1", orgId, "CATALOG_PRODUCT_IMAGE", "PUBLIC", false, "ATTACHED",
                    "public-catalog", "catalog_product_image/p.png", "https://cdn.supa/p.png", "p.png", "image/png",
                    null, "commerce-service", "PRODUCT", "prod-1");
            insertLegacyRow(stmt, logoId, "u-1", orgId, "ORG_LOGO", "PUBLIC", false, "VERIFIED",
                    "public-catalog", "org_logo/l.png", "https://cdn.supa/l.png", "l.png", "image/png",
                    null, null, null, null);
        }

        var result = Flyway.configure()
                .dataSource(dataSource)
                .schemas(schema)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        assertThat(result.migrationsExecuted).isEqualTo(1);

        try (var conn = dataSource.getConnection();
                var st = conn.createStatement();
                var rs = st.executeQuery("""
                        SELECT id, purpose, visibility, immutable, status, bucket, object_key, public_url,
                               reservation_id, owner_service, owner_entity_type, owner_entity_id
                        FROM legacy_upgrade_test.media_assets
                        """)) {
            int count = 0;
            while (rs.next()) {
                count++;
                UUID id = (UUID) rs.getObject("id");
                if (id.equals(legalId)) {
                    assertThat(rs.getString("purpose")).isEqualTo("PRIVATE_DOCUMENT");
                    assertThat(rs.getString("status")).isEqualTo("ATTACHED");
                    assertThat(rs.getString("bucket")).isEqualTo("organization-evidence");
                    assertThat(rs.getString("owner_service")).isEqualTo("provider-service");
                } else if (id.equals(disputeId)) {
                    assertThat(rs.getString("purpose")).isEqualTo("PRIVATE_EVIDENCE");
                    assertThat(rs.getString("status")).isEqualTo("RESERVED");
                    assertThat((UUID) rs.getObject("reservation_id")).isEqualTo(disputeResId);
                    assertThat(rs.getString("owner_entity_id")).isEqualTo("disp-1");
                } else if (id.equals(workId)) {
                    assertThat(rs.getString("purpose")).isEqualTo("PRIVATE_IMAGE");
                    assertThat(rs.getString("object_key")).isEqualTo("booking_work_evidence/tech-1/w.jpg");
                } else if (id.equals(productId)) {
                    assertThat(rs.getString("purpose")).isEqualTo("PUBLIC_IMAGE");
                    assertThat(rs.getBoolean("immutable")).isFalse();
                    assertThat(rs.getString("public_url")).isEqualTo("https://cdn.supa/p.png");
                } else if (id.equals(logoId)) {
                    assertThat(rs.getString("purpose")).isEqualTo("PUBLIC_AVATAR");
                    assertThat(rs.getString("visibility")).isEqualTo("PUBLIC");
                }
            }
            assertThat(count).isEqualTo(5);
        }
    }

    private static void insertLegacyRow(
            PreparedStatement stmt,
            UUID id,
            String uploader,
            UUID orgId,
            String purpose,
            String visibility,
            boolean immutable,
            String status,
            String bucket,
            String objectKey,
            String publicUrl,
            String fileName,
            String contentType,
            UUID reservationId,
            String ownerService,
            String ownerEntityType,
            String ownerEntityId) throws Exception {
        stmt.setObject(1, id);
        stmt.setString(2, uploader);
        stmt.setObject(3, orgId);
        stmt.setString(4, purpose);
        stmt.setString(5, visibility);
        stmt.setBoolean(6, immutable);
        stmt.setString(7, status);
        stmt.setString(8, bucket);
        stmt.setString(9, objectKey);
        stmt.setString(10, publicUrl);
        stmt.setString(11, fileName);
        stmt.setString(12, contentType);
        stmt.setObject(13, reservationId);
        stmt.setString(14, ownerService);
        stmt.setString(15, ownerEntityType);
        stmt.setString(16, ownerEntityId);
        stmt.executeUpdate();
    }
}
