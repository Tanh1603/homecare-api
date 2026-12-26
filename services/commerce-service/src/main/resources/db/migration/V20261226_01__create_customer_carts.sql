-- Persistent authenticated cross-platform Customer shopping cart (no Guest Cart).
-- Authoritative store in commerce-service PostgreSQL; preserves single-merchant rule,
-- optional target_device_id line separation, optional installation selection on carts,
-- positive quantities, and optimistic concurrency via version.

CREATE TABLE IF NOT EXISTS carts (
    id UUID PRIMARY KEY,
    customer_id VARCHAR(128) NOT NULL UNIQUE,
    merchant_id UUID NULL,
    installation_offering_id UUID NULL,
    installation_product_id UUID NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS cart_items (
    id UUID PRIMARY KEY,
    cart_id UUID NOT NULL REFERENCES carts(id) ON DELETE CASCADE,
    product_id UUID NOT NULL,
    quantity INT NOT NULL CHECK (quantity > 0),
    target_device_id UUID NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_cart_items_cart_id ON cart_items (cart_id);

-- Prevent duplicate logical cart lines when target_device_id is NULL
CREATE UNIQUE INDEX IF NOT EXISTS uq_cart_items_cart_product_device
    ON cart_items (cart_id, product_id, COALESCE(target_device_id, '00000000-0000-0000-0000-000000000000'::uuid));
