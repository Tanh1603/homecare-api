-- Additive P1 migration for COD & After-Sales (orders, order_return_requests, commerce_refund_operations).
-- Safe for online PostgreSQL deployment: bounded lock timeout, nullable/defaulted columns, no table rewrites.
SET LOCAL lock_timeout = '5s';

-- 1. Orders: payment method + COD dispatch/collection/failure metadata
ALTER TABLE IF EXISTS orders
    ADD COLUMN IF NOT EXISTS payment_method VARCHAR(32) NOT NULL DEFAULT 'VNPAY',
    ADD COLUMN IF NOT EXISTS dispatched_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS cod_collected_amount BIGINT,
    ADD COLUMN IF NOT EXISTS cod_collected_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS cod_collected_by_profile_id VARCHAR(255),
    ADD COLUMN IF NOT EXISTS delivery_failure_reason VARCHAR(1000),
    ADD COLUMN IF NOT EXISTS delivery_failure_condition VARCHAR(32),
    ADD COLUMN IF NOT EXISTS delivery_failed_at TIMESTAMPTZ;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM information_schema.columns
        WHERE table_schema = current_schema()
          AND table_name = 'orders'
          AND column_name = 'quote_expires_at'
    ) THEN
        CREATE INDEX IF NOT EXISTS idx_orders_status_payment_method_quote_expires
            ON orders (status, payment_method, quote_expires_at);
    END IF;
END $$;

-- 2. Order return requests: physical receipt & inspection metadata
ALTER TABLE IF EXISTS order_return_requests
    ADD COLUMN IF NOT EXISTS received_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS received_by_profile_id VARCHAR(255),
    ADD COLUMN IF NOT EXISTS received_condition VARCHAR(32),
    ADD COLUMN IF NOT EXISTS inspection_note VARCHAR(1000);

-- 3. Refund operations: immutable reference, claim/takeover fencing, proof evidence, audit trail
ALTER TABLE IF EXISTS commerce_refund_operations
    ADD COLUMN IF NOT EXISTS refund_reference VARCHAR(64),
    ADD COLUMN IF NOT EXISTS refund_method VARCHAR(32),
    ADD COLUMN IF NOT EXISTS claim_version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS claimed_by_profile_id VARCHAR(255),
    ADD COLUMN IF NOT EXISTS claimed_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS claim_expires_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS proof_media_id UUID,
    ADD COLUMN IF NOT EXISTS proof_object_key VARCHAR(512),
    ADD COLUMN IF NOT EXISTS claim_audit_json TEXT,
    ADD COLUMN IF NOT EXISTS completed_at TIMESTAMPTZ;

DO $$
BEGIN
    IF to_regclass(current_schema() || '.commerce_refund_operations') IS NOT NULL THEN
        CREATE UNIQUE INDEX IF NOT EXISTS uq_commerce_refund_operations_refund_reference
            ON commerce_refund_operations (refund_reference)
            WHERE refund_reference IS NOT NULL;
    END IF;
END $$;
