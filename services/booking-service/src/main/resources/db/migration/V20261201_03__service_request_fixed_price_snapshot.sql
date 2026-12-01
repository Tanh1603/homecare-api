ALTER TABLE service_requests ADD COLUMN agreed_fixed_price BIGINT CHECK (agreed_fixed_price >= 0);
