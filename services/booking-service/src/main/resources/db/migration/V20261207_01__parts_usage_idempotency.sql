ALTER TABLE booking_parts_usage
    ADD COLUMN IF NOT EXISTS idempotency_key VARCHAR(128);

CREATE UNIQUE INDEX IF NOT EXISTS uq_booking_parts_usage_idem
    ON booking_parts_usage(booking_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
