-- MVP-03.2: Credential expiry/reminder tracking and category qualification policy versioning
-- Forward-only migration after V20261204_02.

ALTER TABLE service_categories
    ADD COLUMN IF NOT EXISTS policy_version INT NOT NULL DEFAULT 1;

ALTER TABLE credentials
    ADD COLUMN IF NOT EXISTS renewal_reminder_30d_sent_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS renewal_reminder_7d_sent_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS expired_notified_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_credentials_status_expires_at
    ON credentials (status, expires_at);
