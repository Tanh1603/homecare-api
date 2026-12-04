-- MVP-03.2: Credential expiry/reminder tracking and category qualification policy/optimistic versioning
-- Forward-only migration after V20261204_02.

ALTER TABLE service_categories
    ADD COLUMN IF NOT EXISTS policy_version INT NOT NULL DEFAULT 1,
    ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE credentials
    ADD COLUMN IF NOT EXISTS renewal_reminder_stage INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS expired_notified_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_credentials_status_expires_at
    ON credentials (status, expires_at);
