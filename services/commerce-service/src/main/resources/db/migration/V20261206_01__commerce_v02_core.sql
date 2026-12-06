ALTER TABLE orders
    ADD COLUMN IF NOT EXISTS booking_id UUID,
    ADD COLUMN IF NOT EXISTS install_provider_id UUID,
    ADD COLUMN IF NOT EXISTS install_consent_accepted BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS install_consent_version VARCHAR(64);

ALTER TABLE order_lines
    ADD COLUMN IF NOT EXISTS delivered_quantity INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS delivered_unit_keys TEXT,
    ADD COLUMN IF NOT EXISTS compatibility_status VARCHAR(32),
    ADD COLUMN IF NOT EXISTS compatibility_acknowledged BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE order_lines
SET delivered_quantity = quantity
WHERE fulfillment_status IN ('DELIVERED', 'RETURNED', 'EXCHANGED')
  AND delivered_quantity = 0;

ALTER TABLE order_component_snapshots
    ADD COLUMN IF NOT EXISTS provider_consent_accepted BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS consent_recorded_at TIMESTAMP WITH TIME ZONE,
    ADD COLUMN IF NOT EXISTS consent_version VARCHAR(64);
