CREATE TABLE media_assets (
    id                      UUID PRIMARY KEY,
    uploader_user_id        VARCHAR(255) NOT NULL,
    organization_id         UUID NULL,
    purpose                 VARCHAR(64)  NOT NULL,
    visibility              VARCHAR(16)  NOT NULL,
    immutable               BOOLEAN      NOT NULL DEFAULT TRUE,
    status                  VARCHAR(32)  NOT NULL,
    bucket                  VARCHAR(120) NOT NULL,
    object_key              VARCHAR(500) NOT NULL,
    staging_bucket          VARCHAR(120) NULL,
    staging_object_key      VARCHAR(500) NULL,
    public_url              VARCHAR(500) NULL,
    original_file_name      VARCHAR(255) NOT NULL,
    declared_content_type   VARCHAR(100) NOT NULL,
    detected_content_type   VARCHAR(100) NULL,
    expected_size_bytes     BIGINT       NULL,
    size_bytes              BIGINT       NULL,
    sha256                  VARCHAR(64)  NULL,
    reservation_id          UUID         NULL,
    owner_service           VARCHAR(64)  NULL,
    owner_entity_type       VARCHAR(64)  NULL,
    owner_entity_id         VARCHAR(120) NULL,
    upload_url_expires_at   TIMESTAMPTZ  NOT NULL,
    reservation_expires_at  TIMESTAMPTZ  NULL,
    expires_at              TIMESTAMPTZ  NOT NULL,
    delete_after            TIMESTAMPTZ  NULL,
    delete_attempts         INT          NOT NULL DEFAULT 0,
    last_delete_error       VARCHAR(500) NULL,
    created_at              TIMESTAMPTZ  NOT NULL,
    updated_at              TIMESTAMPTZ  NOT NULL,
    version                 BIGINT       NOT NULL DEFAULT 0
);

CREATE INDEX idx_media_assets_status_expires
    ON media_assets (status, expires_at);

CREATE INDEX idx_media_assets_status_delete_after
    ON media_assets (status, delete_after);

CREATE INDEX idx_media_assets_reserving_exp
    ON media_assets (status, reservation_expires_at);

CREATE INDEX idx_media_assets_owner_recon
    ON media_assets (owner_service, status, reservation_expires_at);

CREATE INDEX idx_media_assets_reservation_id
    ON media_assets (reservation_id);

CREATE INDEX idx_media_assets_uploader_created
    ON media_assets (uploader_user_id, created_at DESC);

CREATE TABLE media_processed_events (
    event_id      UUID PRIMARY KEY,
    event_type    VARCHAR(80) NOT NULL,
    processed_at  TIMESTAMPTZ NOT NULL
);
