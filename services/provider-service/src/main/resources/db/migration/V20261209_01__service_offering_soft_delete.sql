ALTER TABLE service_offerings
    ADD COLUMN IF NOT EXISTS deleted_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_service_offerings_provider_not_deleted
    ON service_offerings (provider_id, created_at DESC)
    WHERE deleted_at IS NULL;
