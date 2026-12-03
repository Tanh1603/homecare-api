-- MVP-03.1: Dynamic Service Category Qualification Policy & Reusable Credential Registry

ALTER TABLE service_categories
    ADD COLUMN IF NOT EXISTS risk_level VARCHAR(20) NOT NULL DEFAULT 'LOW';

ALTER TABLE service_categories
    ALTER COLUMN risk_level SET DEFAULT 'LOW';

UPDATE service_categories
SET risk_level = 'HIGH'
WHERE requires_qualification = TRUE
  AND risk_level = 'LOW';

CREATE TABLE IF NOT EXISTS credential_types (
    id UUID PRIMARY KEY,
    code VARCHAR(60) NOT NULL,
    name VARCHAR(150) NOT NULL,
    description VARCHAR(500),
    default_target_scope VARCHAR(20) NOT NULL DEFAULT 'ORGANIZATION',
    default_requires_expiry BOOLEAN NOT NULL DEFAULT TRUE,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_by VARCHAR(255),
    updated_by VARCHAR(255)
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_credential_types_code_upper
    ON credential_types (UPPER(code));

CREATE TABLE IF NOT EXISTS category_requirements (
    id UUID PRIMARY KEY,
    category_id UUID NOT NULL REFERENCES service_categories(id) ON DELETE CASCADE,
    credential_type_id UUID NOT NULL REFERENCES credential_types(id),
    target_scope VARCHAR(20) NOT NULL DEFAULT 'ORGANIZATION',
    required BOOLEAN NOT NULL DEFAULT TRUE,
    requires_expiry BOOLEAN NOT NULL DEFAULT FALSE,
    display_order INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_cat_req_cat_type_scope
    ON category_requirements (category_id, credential_type_id, target_scope);

CREATE INDEX IF NOT EXISTS idx_cat_req_category_order
    ON category_requirements (category_id, display_order, created_at);

CREATE TABLE IF NOT EXISTS credentials (
    id UUID PRIMARY KEY,
    owner_type VARCHAR(20) NOT NULL DEFAULT 'ORGANIZATION',
    owner_id UUID NOT NULL,
    credential_type_id UUID NOT NULL REFERENCES credential_types(id),
    certificate_number VARCHAR(100),
    issued_by VARCHAR(150),
    issued_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ,
    status VARCHAR(30) NOT NULL DEFAULT 'PENDING',
    rejection_reason VARCHAR(500),
    verified_by VARCHAR(255),
    verified_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_by VARCHAR(255),
    updated_by VARCHAR(255)
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_credentials_owner_type
    ON credentials (owner_type, owner_id, credential_type_id);

CREATE INDEX IF NOT EXISTS idx_credentials_owner
    ON credentials (owner_type, owner_id);

CREATE TABLE IF NOT EXISTS credential_documents (
    id UUID PRIMARY KEY,
    credential_id UUID NOT NULL REFERENCES credentials(id) ON DELETE CASCADE,
    media_id UUID,
    object_key VARCHAR(500),
    bucket VARCHAR(120),
    file_name VARCHAR(255),
    content_type VARCHAR(120),
    file_size BIGINT,
    uploaded_by VARCHAR(255),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_credential_documents_credential
    ON credential_documents (credential_id, created_at);

-- Seed canonical credential types for high-risk service categories
INSERT INTO credential_types (
    id, code, name, description, default_target_scope, default_requires_expiry, active, created_at, updated_at, created_by, updated_by
) VALUES
    ('22222222-2222-4222-8222-222222222201', 'REFRIGERATION_LICENSE', 'Chứng chỉ hành nghề điện lạnh',
     'Giấy phép / chứng chỉ hành nghề lắp đặt, sửa chữa và xử lý môi chất lạnh', 'ORGANIZATION', TRUE, TRUE, NOW(), NOW(), 'system-seed', 'system-seed'),
    ('22222222-2222-4222-8222-222222222202', 'ELECTRICAL_SAFETY_CERT', 'Chứng chỉ an toàn điện',
     'Thẻ an toàn điện / chứng nhận đủ điều kiện thi công sửa chữa điện dân dụng', 'ORGANIZATION', TRUE, TRUE, NOW(), NOW(), 'system-seed', 'system-seed'),
    ('22222222-2222-4222-8222-222222222203', 'GAS_APPLIANCE_SAFETY_CERT', 'Chứng nhận an toàn thiết bị gas & nhiệt',
     'Chứng nhận kiểm định và an toàn lắp đặt bảo trì bình nóng lạnh, thiết bị gas', 'ORGANIZATION', TRUE, TRUE, NOW(), NOW(), 'system-seed', 'system-seed')
ON CONFLICT DO NOTHING;

-- Link seeded high-risk categories to canonical credential requirements
INSERT INTO category_requirements (id, category_id, credential_type_id, target_scope, required, requires_expiry, display_order, created_at, updated_at)
SELECT '33333333-3333-4333-8333-333333333301', sc.id, ct.id, 'ORGANIZATION', TRUE, TRUE, 1, NOW(), NOW()
FROM service_categories sc
JOIN credential_types ct ON UPPER(ct.code) = 'REFRIGERATION_LICENSE'
WHERE UPPER(sc.code) = 'AC_REPAIR_INSTALL'
ON CONFLICT DO NOTHING;

INSERT INTO category_requirements (id, category_id, credential_type_id, target_scope, required, requires_expiry, display_order, created_at, updated_at)
SELECT '33333333-3333-4333-8333-333333333302', sc.id, ct.id, 'ORGANIZATION', TRUE, TRUE, 1, NOW(), NOW()
FROM service_categories sc
JOIN credential_types ct ON UPPER(ct.code) = 'ELECTRICAL_SAFETY_CERT'
WHERE UPPER(sc.code) = 'ELECTRICAL_REPAIR'
ON CONFLICT DO NOTHING;

INSERT INTO category_requirements (id, category_id, credential_type_id, target_scope, required, requires_expiry, display_order, created_at, updated_at)
SELECT '33333333-3333-4333-8333-333333333303', sc.id, ct.id, 'ORGANIZATION', TRUE, TRUE, 1, NOW(), NOW()
FROM service_categories sc
JOIN credential_types ct ON UPPER(ct.code) = 'GAS_APPLIANCE_SAFETY_CERT'
WHERE UPPER(sc.code) = 'WATER_HEATER_GAS'
ON CONFLICT DO NOTHING;

-- Migrate only legacy qualifications that have actual uploaded evidence into PENDING credentials (never auto-verify).
-- Legacy provider_category_qualifications rows stay intact as read-only archive for historical auditability.
INSERT INTO credentials (
    id, owner_type, owner_id, credential_type_id, status, rejection_reason,
    created_at, updated_at, created_by, updated_by
)
SELECT
    pcq.id,
    'ORGANIZATION',
    pcq.provider_id,
    ct.id,
    CASE
        WHEN pcq.status IN ('REJECTED', 'REVOKED') THEN pcq.status
        ELSE 'PENDING'
    END,
    CASE
        WHEN pcq.status IN ('REJECTED', 'REVOKED') THEN pcq.reason
        ELSE 'Migrated from legacy qualification record; requires review against MVP-03.1 policy and expiry date.'
    END,
    COALESCE(pcq.created_at, NOW()),
    COALESCE(pcq.updated_at, NOW()),
    'migration-v20261204',
    'migration-v20261204'
FROM provider_category_qualifications pcq
JOIN service_categories sc ON UPPER(sc.code) = UPPER(pcq.category)
JOIN category_requirements cr ON cr.category_id = sc.id AND cr.target_scope = 'ORGANIZATION'
JOIN credential_types ct ON ct.id = cr.credential_type_id
WHERE BTRIM(COALESCE(pcq.evidence_refs, '')) NOT IN ('', '[]')
ON CONFLICT DO NOTHING;

INSERT INTO credential_documents (
    id, credential_id, object_key, file_name, uploaded_by, created_at
)
SELECT
    c.id,
    c.id,
    LEFT(pcq.evidence_refs, 500),
    'migrated-legacy-evidence',
    'migration-v20261204',
    COALESCE(pcq.updated_at, NOW())
FROM provider_category_qualifications pcq
JOIN credentials c ON c.id = pcq.id
WHERE BTRIM(COALESCE(pcq.evidence_refs, '')) NOT IN ('', '[]')
  AND NOT EXISTS (
      SELECT 1 FROM credential_documents cd WHERE cd.credential_id = c.id
  )
ON CONFLICT DO NOTHING;
