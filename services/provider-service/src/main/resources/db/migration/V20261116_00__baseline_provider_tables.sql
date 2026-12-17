-- Baseline idempotent schema for provider-service (enables Flyway bootstrap on clean/empty databases)
CREATE TABLE IF NOT EXISTS providers (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL,
    owner_profile_id VARCHAR(255) NOT NULL DEFAULT 'demo-organization',
    name VARCHAR(255) NOT NULL,
    description VARCHAR(1000),
    city VARCHAR(255) NOT NULL,
    phone VARCHAR(255) NOT NULL,
    logo_media_id UUID,
    logo_url VARCHAR(500),
    cover_media_id UUID,
    cover_url VARCHAR(500),
    short_intro VARCHAR(300),
    detailed_description TEXT,
    public_phone VARCHAR(50),
    public_email VARCHAR(255),
    rating_avg DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    review_count INTEGER NOT NULL DEFAULT 0,
    rating_calculated_at TIMESTAMPTZ,
    rating_revision BIGINT NOT NULL DEFAULT 0,
    buffer_prep_minutes INTEGER,
    buffer_travel_minutes INTEGER,
    buffer_cleanup_minutes INTEGER,
    status VARCHAR(255) NOT NULL,
    version BIGINT,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS organizations (
    id UUID PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    type VARCHAR(30) NOT NULL,
    legal_entity_type VARCHAR(30),
    status VARCHAR(30) NOT NULL DEFAULT 'PENDING',
    reject_reason VARCHAR(1000),
    resubmit_count INTEGER NOT NULL DEFAULT 0,
    identity_verified BOOLEAN NOT NULL DEFAULT FALSE,
    identity_evidence_refs TEXT,
    identity_verified_by VARCHAR(255),
    identity_verified_at TIMESTAMPTZ,
    pending_legal_entity_upgrade VARCHAR(30),
    pending_type_upgrade VARCHAR(30),
    tax_code VARCHAR(100),
    phone VARCHAR(50) NOT NULL,
    city VARCHAR(150) NOT NULL,
    address VARCHAR(500),
    description VARCHAR(1000),
    owner_user_id VARCHAR(255) NOT NULL,
    version BIGINT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS organization_members (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL,
    user_id VARCHAR(255) NOT NULL,
    role VARCHAR(30) NOT NULL,
    status VARCHAR(30) NOT NULL DEFAULT 'ACTIVE',
    joined_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uk_org_member_org_user UNIQUE (organization_id, user_id)
);

CREATE TABLE IF NOT EXISTS provider_outbox_events (
    id UUID PRIMARY KEY,
    aggregate_type VARCHAR(100) NOT NULL,
    aggregate_id UUID NOT NULL,
    event_type VARCHAR(120) NOT NULL,
    routing_key VARCHAR(120) NOT NULL,
    payload_json TEXT NOT NULL,
    status VARCHAR(30) NOT NULL DEFAULT 'PENDING',
    retry_count INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ,
    published_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS service_offerings (
    id UUID PRIMARY KEY,
    provider_id UUID NOT NULL,
    name VARCHAR(255) NOT NULL,
    category VARCHAR(255) NOT NULL,
    description VARCHAR(1000),
    short_description VARCHAR(300),
    included_work TEXT,
    excluded_work TEXT,
    preparation_notes TEXT,
    thumbnail_media_id UUID,
    thumbnail_url VARCHAR(500),
    gallery_media JSONB NOT NULL DEFAULT '[]'::jsonb,
    attributes JSONB NOT NULL DEFAULT '{}'::jsonb,
    compatibility_mode VARCHAR(30) NOT NULL DEFAULT 'NOT_APPLICABLE',
    device_compatibility JSONB NOT NULL DEFAULT '{}'::jsonb,
    base_price BIGINT NOT NULL,
    price_type VARCHAR(30) NOT NULL DEFAULT 'FIXED',
    inspection_fee BIGINT,
    inspection_fee_policy VARCHAR(30) NOT NULL DEFAULT 'NO_FEE',
    inspection_fee_audit_flag BOOLEAN NOT NULL DEFAULT FALSE,
    workmanship_duration_days INTEGER NOT NULL DEFAULT 7,
    price_version INTEGER NOT NULL DEFAULT 1,
    estimated_duration_minutes INTEGER NOT NULL,
    publication_status VARCHAR(20) NOT NULL,
    active BOOLEAN NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ
);

CREATE TABLE IF NOT EXISTS technicians (
    id UUID PRIMARY KEY,
    profile_id VARCHAR(255) NOT NULL UNIQUE,
    provider_id UUID NOT NULL,
    full_name VARCHAR(255) NOT NULL,
    specialties VARCHAR(255) NOT NULL,
    service_area_codes TEXT,
    experience_years INTEGER NOT NULL,
    rating_avg DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    active_allocations INTEGER NOT NULL DEFAULT 0,
    status VARCHAR(255) NOT NULL,
    is_online BOOLEAN NOT NULL DEFAULT TRUE,
    version BIGINT,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS schedule_windows (
    id UUID PRIMARY KEY,
    technician_id UUID NOT NULL,
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ NOT NULL,
    status VARCHAR(255) NOT NULL,
    allocated_booking_id UUID,
    source VARCHAR(24) NOT NULL DEFAULT 'MANUAL',
    origin_rule_id UUID,
    version BIGINT,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS technician_allocations (
    id UUID PRIMARY KEY,
    intent_id VARCHAR(255) NOT NULL UNIQUE,
    operation_id UUID,
    booking_id UUID NOT NULL,
    technician_id UUID NOT NULL,
    provider_id UUID NOT NULL,
    service_id UUID,
    service_category VARCHAR(100),
    service_area_code VARCHAR(100),
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ NOT NULL,
    effective_starts_at TIMESTAMPTZ,
    effective_ends_at TIMESTAMPTZ,
    status VARCHAR(255) NOT NULL,
    assignment_status VARCHAR(32) NOT NULL DEFAULT 'COMMITTED',
    generation BIGINT NOT NULL DEFAULT 1,
    offer_expires_at TIMESTAMPTZ,
    committed_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS provider_allocation_operations (
    operation_id UUID PRIMARY KEY,
    booking_id UUID NOT NULL,
    status VARCHAR(255) NOT NULL,
    failure_reason VARCHAR(255),
    allocation_id UUID,
    technician_id UUID,
    provider_id UUID,
    technician_profile_id VARCHAR(255),
    technician_name VARCHAR(255),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);
