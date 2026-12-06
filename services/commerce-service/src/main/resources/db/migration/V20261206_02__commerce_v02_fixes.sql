ALTER TABLE merchants
    ADD COLUMN IF NOT EXISTS last_lifecycle_event_at TIMESTAMP WITH TIME ZONE;

ALTER TABLE order_component_snapshots
    ADD COLUMN IF NOT EXISTS product_ready BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS entitlement_status VARCHAR(32) NOT NULL DEFAULT 'NOT_APPLICABLE',
    ADD COLUMN IF NOT EXISTS installation_booking_id UUID;

ALTER TABLE order_return_requests
    ADD COLUMN IF NOT EXISTS returned_unit_keys TEXT;

ALTER TABLE order_lines
    ADD COLUMN IF NOT EXISTS parts_consumed_qty INTEGER NOT NULL DEFAULT 0;
