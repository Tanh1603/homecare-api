DROP INDEX IF EXISTS uq_installation_booking_order_line;

ALTER TABLE bookings
    ADD COLUMN IF NOT EXISTS unit_key VARCHAR(128),
    ADD COLUMN IF NOT EXISTS dependency_type VARCHAR(32);

CREATE UNIQUE INDEX IF NOT EXISTS uq_installation_booking_order_line_unit
    ON bookings(order_line_id, unit_key)
    WHERE purpose = 'INSTALLATION'
      AND order_line_id IS NOT NULL
      AND unit_key IS NOT NULL
      AND status <> 'CANCELLED';

ALTER TABLE booking_parts_usage
    ADD COLUMN IF NOT EXISTS order_line_id UUID;
