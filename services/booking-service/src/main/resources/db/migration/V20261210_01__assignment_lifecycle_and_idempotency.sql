-- Assignment commitment lifecycle, generation fencing, and client idempotency key

ALTER TABLE bookings
    ADD COLUMN IF NOT EXISTS assignment_status VARCHAR(32) NOT NULL DEFAULT 'UNASSIGNED',
    ADD COLUMN IF NOT EXISTS assignment_generation BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS offer_expires_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS assignment_committed_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS reassignment_reason VARCHAR(500),
    ADD COLUMN IF NOT EXISTS client_request_id VARCHAR(128),
    ADD COLUMN IF NOT EXISTS declined_technician_ids TEXT;

UPDATE bookings
SET assignment_status = CASE
        WHEN status = 'CANCELLED' THEN 'UNASSIGNED'
        WHEN assigned_technician_id IS NOT NULL THEN 'COMMITTED'
        ELSE assignment_status
    END,
    assignment_generation = CASE
        WHEN assigned_technician_id IS NOT NULL AND assignment_generation = 0 THEN 1
        ELSE assignment_generation
    END,
    assignment_committed_at = CASE
        WHEN assigned_technician_id IS NOT NULL AND status <> 'CANCELLED'
            THEN COALESCE(assignment_committed_at, updated_at, created_at)
        ELSE assignment_committed_at
    END
WHERE assigned_technician_id IS NOT NULL
  AND assignment_status = 'UNASSIGNED';

CREATE UNIQUE INDEX IF NOT EXISTS uq_bookings_requester_client_request
    ON bookings (requester_profile_id, client_request_id)
    WHERE client_request_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_bookings_offer_expires
    ON bookings (assignment_status, offer_expires_at)
    WHERE assignment_status = 'OFFERED';
