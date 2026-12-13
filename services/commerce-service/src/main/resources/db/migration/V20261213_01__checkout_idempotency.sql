ALTER TABLE orders
    ADD COLUMN idempotency_key VARCHAR(128),
    ADD COLUMN request_fingerprint VARCHAR(64);
CREATE UNIQUE INDEX uq_orders_buyer_key ON orders (buyer_profile_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

ALTER TABLE payment_attempts
    ADD COLUMN buyer_profile_id VARCHAR(255),
    ADD COLUMN idempotency_key VARCHAR(128),
    ADD COLUMN request_fingerprint VARCHAR(64);
CREATE UNIQUE INDEX uq_attempts_buyer_order_key ON payment_attempts (buyer_profile_id, order_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
