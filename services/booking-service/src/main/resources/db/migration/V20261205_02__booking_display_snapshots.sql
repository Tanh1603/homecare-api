ALTER TABLE bookings
    ADD COLUMN IF NOT EXISTS provider_name VARCHAR(255),
    ADD COLUMN IF NOT EXISTS service_category_code VARCHAR(100),
    ADD COLUMN IF NOT EXISTS service_category_name VARCHAR(255);

ALTER TABLE service_requests
    ADD COLUMN IF NOT EXISTS provider_name_snapshot VARCHAR(255),
    ADD COLUMN IF NOT EXISTS service_category_name_snapshot VARCHAR(255);
