-- Baseline idempotent schema for commerce-service (enables Flyway bootstrap on clean/empty databases)
CREATE TABLE IF NOT EXISTS merchants (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL,
    owner_profile_id VARCHAR(255) NOT NULL,
    name VARCHAR(255) NOT NULL,
    city VARCHAR(255) NOT NULL,
    rating_avg DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    status VARCHAR(255) NOT NULL,
    last_lifecycle_event_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS products (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL,
    sku VARCHAR(255) NOT NULL UNIQUE,
    name VARCHAR(255) NOT NULL,
    category VARCHAR(255) NOT NULL,
    brand VARCHAR(255) NOT NULL,
    product_type VARCHAR(255) NOT NULL DEFAULT 'SMALL_PART',
    model VARCHAR(255),
    device_eligibility VARCHAR(32) NOT NULL DEFAULT 'NONE',
    warranty_start_trigger VARCHAR(40) NOT NULL DEFAULT 'DELIVERY_DATE',
    installable BOOLEAN NOT NULL DEFAULT FALSE,
    default_install_category VARCHAR(255),
    warranty_months INTEGER NOT NULL DEFAULT 0,
    return_window_days INTEGER NOT NULL DEFAULT 7,
    description VARCHAR(1500),
    image_url VARCHAR(255),
    image_media_id UUID,
    unit_price BIGINT NOT NULL,
    status VARCHAR(255) NOT NULL,
    rating_avg DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    review_count INTEGER NOT NULL DEFAULT 0,
    rating_calculated_at TIMESTAMPTZ,
    rating_revision BIGINT NOT NULL DEFAULT 0,
    version BIGINT,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS inventories (
    id UUID PRIMARY KEY,
    product_id UUID NOT NULL UNIQUE,
    available_qty INTEGER NOT NULL,
    reserved_qty INTEGER NOT NULL,
    version BIGINT,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS inventory_reservation (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL,
    inventory_balance_id UUID NOT NULL,
    product_id UUID NOT NULL,
    quantity INTEGER NOT NULL,
    status VARCHAR(255) NOT NULL,
    reserved_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    resolved_at TIMESTAMPTZ,
    version BIGINT
);

CREATE TABLE IF NOT EXISTS orders (
    id UUID PRIMARY KEY,
    buyer_profile_id VARCHAR(255) NOT NULL,
    buyer_name VARCHAR(255),
    merchant_id UUID NOT NULL,
    shipping_address VARCHAR(255) NOT NULL,
    shipping_address_id UUID,
    shipping_recipient_name VARCHAR(255),
    shipping_phone VARCHAR(50),
    shipping_address_line VARCHAR(500),
    shipping_ward_code VARCHAR(32),
    shipping_ward_name VARCHAR(255),
    shipping_province_code VARCHAR(32),
    shipping_province_name VARCHAR(255),
    shipping_formatted_address VARCHAR(1000),
    shipping_latitude DOUBLE PRECISION,
    shipping_longitude DOUBLE PRECISION,
    install_offering_id UUID,
    booking_id UUID,
    install_provider_id UUID,
    install_consent_accepted BOOLEAN NOT NULL DEFAULT FALSE,
    install_consent_version VARCHAR(64),
    service_address_id UUID,
    preferred_install_start TIMESTAMPTZ,
    install_amount BIGINT NOT NULL DEFAULT 0,
    total_amount BIGINT NOT NULL,
    status VARCHAR(255) NOT NULL,
    payment_status VARCHAR(255) NOT NULL,
    payment_method VARCHAR(32) NOT NULL DEFAULT 'VNPAY',
    dispatched_at TIMESTAMPTZ,
    cod_collected_amount BIGINT,
    cod_collected_at TIMESTAMPTZ,
    cod_collected_by_profile_id VARCHAR(255),
    delivery_failure_reason VARCHAR(1000),
    delivery_failure_condition VARCHAR(32),
    delivery_failed_at TIMESTAMPTZ,
    quote_expires_at TIMESTAMPTZ NOT NULL,
    version BIGINT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS order_lines (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL,
    product_id UUID NOT NULL,
    target_device_id UUID,
    product_name VARCHAR(255) NOT NULL,
    quantity INTEGER NOT NULL,
    unit_price BIGINT NOT NULL,
    line_total BIGINT NOT NULL,
    fulfillment_status VARCHAR(255) NOT NULL,
    delivered_quantity INTEGER NOT NULL DEFAULT 0,
    delivered_unit_keys TEXT,
    compatibility_status VARCHAR(32),
    compatibility_acknowledged BOOLEAN NOT NULL DEFAULT FALSE,
    parts_consumed_qty INTEGER NOT NULL DEFAULT 0,
    delivered_at TIMESTAMPTZ
);

CREATE TABLE IF NOT EXISTS order_return_requests (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL,
    order_line_id UUID NOT NULL,
    product_id UUID NOT NULL,
    product_name VARCHAR(255) NOT NULL,
    buyer_profile_id VARCHAR(255) NOT NULL,
    buyer_name VARCHAR(255),
    organization_id UUID NOT NULL,
    return_type VARCHAR(255) NOT NULL,
    quantity INTEGER NOT NULL,
    reason VARCHAR(1000) NOT NULL,
    status VARCHAR(255) NOT NULL,
    resolution_note VARCHAR(1000),
    created_at TIMESTAMPTZ NOT NULL,
    resolved_at TIMESTAMPTZ,
    restocked BOOLEAN NOT NULL DEFAULT FALSE,
    returned_unit_keys TEXT,
    received_at TIMESTAMPTZ,
    received_by_profile_id VARCHAR(255),
    received_condition VARCHAR(32),
    inspection_note VARCHAR(1000),
    version BIGINT DEFAULT 0
);

CREATE TABLE IF NOT EXISTS payment_attempts (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL,
    txn_ref VARCHAR(255) NOT NULL UNIQUE,
    provider VARCHAR(255) NOT NULL,
    amount BIGINT NOT NULL,
    status VARCHAR(255) NOT NULL,
    payment_url VARCHAR(2000),
    response_code VARCHAR(255),
    vnp_transaction_no VARCHAR(64),
    vnp_bank_tran_no VARCHAR(64),
    vnp_bank_code VARCHAR(32),
    vnp_pay_date VARCHAR(32),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS commerce_outbox_events (
    id UUID PRIMARY KEY,
    aggregate_type VARCHAR(255) NOT NULL,
    aggregate_id UUID NOT NULL,
    event_type VARCHAR(255) NOT NULL,
    routing_key VARCHAR(255) NOT NULL,
    payload_json TEXT NOT NULL,
    status VARCHAR(255) NOT NULL,
    retry_count INTEGER NOT NULL,
    next_attempt_at TIMESTAMPTZ,
    published_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS commerce_processed_events (
    event_id UUID PRIMARY KEY,
    event_type VARCHAR(120) NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS commerce_refund_operations (
    id UUID PRIMARY KEY,
    return_request_id UUID NOT NULL UNIQUE,
    order_id UUID NOT NULL,
    txn_ref VARCHAR(100),
    vnp_transaction_no VARCHAR(64),
    amount BIGINT NOT NULL,
    status VARCHAR(48) NOT NULL,
    provider_reference VARCHAR(128),
    actor_profile_id VARCHAR(255),
    note VARCHAR(500),
    refund_reference VARCHAR(64) UNIQUE,
    refund_method VARCHAR(32),
    claim_version BIGINT NOT NULL DEFAULT 0,
    claimed_by_profile_id VARCHAR(255),
    claimed_at TIMESTAMPTZ,
    claim_expires_at TIMESTAMPTZ,
    proof_media_id UUID,
    proof_object_key VARCHAR(512),
    claim_audit_json TEXT,
    completed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);
