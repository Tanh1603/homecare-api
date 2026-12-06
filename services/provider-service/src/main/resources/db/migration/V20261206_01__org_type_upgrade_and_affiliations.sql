ALTER TABLE organizations
    ADD COLUMN IF NOT EXISTS pending_type_upgrade VARCHAR(30);

CREATE TABLE IF NOT EXISTS merchant_install_affiliations (
    id UUID PRIMARY KEY,
    merchant_org_id UUID NOT NULL,
    service_org_id UUID NOT NULL,
    status VARCHAR(24) NOT NULL,
    created_by VARCHAR(255) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    approved_at TIMESTAMP WITH TIME ZONE,
    CONSTRAINT chk_affiliation_status CHECK (status IN ('ACTIVE', 'REVOKED')),
    CONSTRAINT uq_merchant_service_affiliation UNIQUE (merchant_org_id, service_org_id)
);

CREATE INDEX IF NOT EXISTS idx_affiliation_merchant
    ON merchant_install_affiliations (merchant_org_id, status);
