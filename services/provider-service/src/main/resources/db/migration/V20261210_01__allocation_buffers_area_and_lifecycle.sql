-- Configurable Org buffers, technician optional service area codes, and assignment commitment lifecycle

ALTER TABLE providers
    ADD COLUMN IF NOT EXISTS buffer_prep_minutes INT,
    ADD COLUMN IF NOT EXISTS buffer_travel_minutes INT,
    ADD COLUMN IF NOT EXISTS buffer_cleanup_minutes INT;

ALTER TABLE technicians
    ADD COLUMN IF NOT EXISTS service_area_codes TEXT;

ALTER TABLE technician_allocations
    ADD COLUMN IF NOT EXISTS service_id UUID,
    ADD COLUMN IF NOT EXISTS service_category VARCHAR(100),
    ADD COLUMN IF NOT EXISTS service_area_code VARCHAR(100),
    ADD COLUMN IF NOT EXISTS assignment_status VARCHAR(32) NOT NULL DEFAULT 'COMMITTED',
    ADD COLUMN IF NOT EXISTS generation BIGINT NOT NULL DEFAULT 1,
    ADD COLUMN IF NOT EXISTS effective_starts_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS effective_ends_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS offer_expires_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS committed_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ;

UPDATE technician_allocations
SET effective_starts_at = COALESCE(effective_starts_at, starts_at),
    effective_ends_at = COALESCE(effective_ends_at, ends_at),
    committed_at = CASE
        WHEN status = 'ALLOCATED' AND assignment_status = 'COMMITTED'
            THEN COALESCE(committed_at, created_at)
        ELSE committed_at
    END,
    updated_at = COALESCE(updated_at, created_at)
WHERE effective_starts_at IS NULL
   OR effective_ends_at IS NULL
   OR updated_at IS NULL;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'chk_tech_allocations_assignment_status'
          AND conrelid = 'technician_allocations'::regclass
    ) THEN
        ALTER TABLE technician_allocations
            ADD CONSTRAINT chk_tech_allocations_assignment_status
            CHECK (assignment_status IN (
                'PLANNED',
                'OFFERED',
                'COMMITTED',
                'REASSIGNING',
                'UNFULFILLABLE',
                'RELEASED',
                'COMPLETED'
            ));
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_tech_allocations_tech_effective_active
    ON technician_allocations (technician_id, effective_starts_at, effective_ends_at)
    WHERE status = 'ALLOCATED';
