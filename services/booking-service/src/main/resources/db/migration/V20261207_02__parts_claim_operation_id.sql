ALTER TABLE booking_parts_usage
    ADD COLUMN IF NOT EXISTS claim_operation_id VARCHAR(128);

ALTER TABLE booking_work_updates
    ADD COLUMN IF NOT EXISTS claim_operation_id VARCHAR(128);

CREATE INDEX IF NOT EXISTS idx_booking_parts_usage_claim_op
    ON booking_parts_usage(claim_operation_id)
    WHERE claim_operation_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_booking_work_updates_claim_op
    ON booking_work_updates(claim_operation_id)
    WHERE claim_operation_id IS NOT NULL;
