ALTER TABLE maintenance_schedules
    ADD COLUMN IF NOT EXISTS idempotency_key VARCHAR(128),
    ADD COLUMN IF NOT EXISTS request_fingerprint VARCHAR(64);

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conname = 'uq_maintenance_schedules_owner_device_idem'
    ) THEN
        ALTER TABLE maintenance_schedules
            ADD CONSTRAINT uq_maintenance_schedules_owner_device_idem
            UNIQUE (owner_profile_id, device_id, idempotency_key);
    END IF;
END $$;
