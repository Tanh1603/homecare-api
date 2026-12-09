ALTER TABLE notifications
    ADD COLUMN IF NOT EXISTS deleted_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_notifications_recipient_active_created
    ON notifications (recipient_id, created_at DESC)
    WHERE deleted_at IS NULL;
