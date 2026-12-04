ALTER TABLE service_offerings
    ADD COLUMN IF NOT EXISTS compatibility_mode VARCHAR(30) NOT NULL DEFAULT 'NOT_APPLICABLE',
    ADD COLUMN IF NOT EXISTS device_compatibility JSONB NOT NULL DEFAULT '{}'::jsonb;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_offering_compatibility_mode') THEN
        ALTER TABLE service_offerings
            ADD CONSTRAINT chk_offering_compatibility_mode
            CHECK (compatibility_mode IN ('NOT_APPLICABLE', 'ALL_OF_SUPPORTED_TYPES', 'RESTRICTED'));
    END IF;
END $$;
