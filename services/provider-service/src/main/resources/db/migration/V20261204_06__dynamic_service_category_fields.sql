CREATE TABLE IF NOT EXISTS service_category_fields (
    id UUID PRIMARY KEY,
    category_id UUID NOT NULL REFERENCES service_categories(id) ON DELETE CASCADE,
    code VARCHAR(60) NOT NULL,
    label VARCHAR(120) NOT NULL,
    help_text VARCHAR(300),
    field_type VARCHAR(20) NOT NULL,
    required BOOLEAN NOT NULL DEFAULT FALSE,
    filterable BOOLEAN NOT NULL DEFAULT FALSE,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    display_order INT NOT NULL DEFAULT 0,
    unit VARCHAR(30),
    min_value NUMERIC(19, 4),
    max_value NUMERIC(19, 4),
    max_length INT,
    options JSONB NOT NULL DEFAULT '[]'::jsonb,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_by VARCHAR(100),
    updated_by VARCHAR(100),
    CONSTRAINT uk_service_category_fields_cat_code UNIQUE (category_id, code),
    CONSTRAINT chk_service_category_fields_type
        CHECK (field_type IN ('TEXT', 'NUMBER', 'BOOLEAN', 'SELECT', 'MULTI_SELECT'))
);

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'uk_service_category_fields_cat_code') THEN
        ALTER TABLE service_category_fields
            ADD CONSTRAINT uk_service_category_fields_cat_code UNIQUE (category_id, code);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_service_category_fields_type') THEN
        ALTER TABLE service_category_fields
            ADD CONSTRAINT chk_service_category_fields_type
            CHECK (field_type IN ('TEXT', 'NUMBER', 'BOOLEAN', 'SELECT', 'MULTI_SELECT'));
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_service_category_fields_cat_active_order
    ON service_category_fields (category_id, active, display_order, code);

ALTER TABLE service_offerings
    ADD COLUMN IF NOT EXISTS attributes JSONB NOT NULL DEFAULT '{}'::jsonb;

-- Seed baseline optional/filterable fields idempotently so existing published offerings remain compatible.
INSERT INTO service_category_fields (
    id, category_id, code, label, help_text, field_type, required, filterable, active,
    display_order, unit, min_value, max_value, max_length, options, created_by, updated_by
)
SELECT
    '31111111-1111-4111-8111-111111111101',
    sc.id,
    'ac_type',
    'Loại máy lạnh',
    'Dòng máy lạnh áp dụng cho gói dịch vụ này',
    'SELECT',
    FALSE,
    TRUE,
    TRUE,
    1,
    NULL,
    NULL,
    NULL,
    NULL,
    '[{"value":"WALL_SPLIT","label":"Treo tường"},{"value":"CASSETTE","label":"Âm trần Cassette"},{"value":"DUCTED","label":"Giấu trần nối ống gió"},{"value":"FLOOR_STANDING","label":"Tủ đứng"}]'::jsonb,
    'system-seed',
    'system-seed'
FROM service_categories sc WHERE sc.code = 'AC_CLEANING_MAINTENANCE'
ON CONFLICT (category_id, code) DO NOTHING;

INSERT INTO service_category_fields (
    id, category_id, code, label, help_text, field_type, required, filterable, active,
    display_order, unit, min_value, max_value, max_length, options, created_by, updated_by
)
SELECT
    '31111111-1111-4111-8111-111111111102',
    sc.id,
    'capacity_btu',
    'Công suất máy tối đa',
    'Công suất làm lạnh tối đa gói dịch vụ hỗ trợ (BTU)',
    'NUMBER',
    FALSE,
    TRUE,
    TRUE,
    2,
    'BTU',
    9000,
    120000,
    NULL,
    '[]'::jsonb,
    'system-seed',
    'system-seed'
FROM service_categories sc WHERE sc.code = 'AC_CLEANING_MAINTENANCE'
ON CONFLICT (category_id, code) DO NOTHING;

INSERT INTO service_category_fields (
    id, category_id, code, label, help_text, field_type, required, filterable, active,
    display_order, unit, min_value, max_value, max_length, options, created_by, updated_by
)
SELECT
    '31111111-1111-4111-8111-111111111103',
    sc.id,
    'inverter_supported',
    'Hỗ trợ máy Inverter',
    'Đánh dấu nếu quy trình phù hợp cho thiết bị Inverter',
    'BOOLEAN',
    FALSE,
    TRUE,
    TRUE,
    3,
    NULL,
    NULL,
    NULL,
    NULL,
    '[]'::jsonb,
    'system-seed',
    'system-seed'
FROM service_categories sc WHERE sc.code = 'AC_CLEANING_MAINTENANCE'
ON CONFLICT (category_id, code) DO NOTHING;

INSERT INTO service_category_fields (
    id, category_id, code, label, help_text, field_type, required, filterable, active,
    display_order, unit, min_value, max_value, max_length, options, created_by, updated_by
)
SELECT
    '31111111-1111-4111-8111-111111111104',
    sc.id,
    'ac_type',
    'Loại máy lạnh',
    'Dòng máy lạnh áp dụng cho sửa chữa/lắp đặt',
    'SELECT',
    FALSE,
    TRUE,
    TRUE,
    1,
    NULL,
    NULL,
    NULL,
    NULL,
    '[{"value":"WALL_SPLIT","label":"Treo tường"},{"value":"CASSETTE","label":"Âm trần Cassette"},{"value":"DUCTED","label":"Giấu trần nối ống gió"},{"value":"FLOOR_STANDING","label":"Tủ đứng"}]'::jsonb,
    'system-seed',
    'system-seed'
FROM service_categories sc WHERE sc.code = 'AC_REPAIR_INSTALL'
ON CONFLICT (category_id, code) DO NOTHING;

INSERT INTO service_category_fields (
    id, category_id, code, label, help_text, field_type, required, filterable, active,
    display_order, unit, min_value, max_value, max_length, options, created_by, updated_by
)
SELECT
    '31111111-1111-4111-8111-111111111105',
    sc.id,
    'capacity_btu',
    'Công suất máy tối đa',
    'Công suất làm lạnh tối đa gói sửa chữa/lắp đặt hỗ trợ (BTU)',
    'NUMBER',
    FALSE,
    TRUE,
    TRUE,
    2,
    'BTU',
    9000,
    120000,
    NULL,
    '[]'::jsonb,
    'system-seed',
    'system-seed'
FROM service_categories sc WHERE sc.code = 'AC_REPAIR_INSTALL'
ON CONFLICT (category_id, code) DO NOTHING;

INSERT INTO service_category_fields (
    id, category_id, code, label, help_text, field_type, required, filterable, active,
    display_order, unit, min_value, max_value, max_length, options, created_by, updated_by
)
SELECT
    '31111111-1111-4111-8111-111111111106',
    sc.id,
    'refrigerant_types',
    'Loại gas hỗ trợ',
    'Các loại môi chất lạnh thợ có sẵn thiết bị xử lý',
    'MULTI_SELECT',
    FALSE,
    TRUE,
    TRUE,
    3,
    NULL,
    NULL,
    NULL,
    NULL,
    '[{"value":"R32","label":"Gas R32"},{"value":"R410A","label":"Gas R410A"},{"value":"R22","label":"Gas R22"}]'::jsonb,
    'system-seed',
    'system-seed'
FROM service_categories sc WHERE sc.code = 'AC_REPAIR_INSTALL'
ON CONFLICT (category_id, code) DO NOTHING;

INSERT INTO service_category_fields (
    id, category_id, code, label, help_text, field_type, required, filterable, active,
    display_order, unit, min_value, max_value, max_length, options, created_by, updated_by
)
SELECT
    '31111111-1111-4111-8111-111111111107',
    sc.id,
    'appliance_subtype',
    'Loại thiết bị gia dụng',
    'Nhóm thiết bị chính của gói dịch vụ',
    'SELECT',
    FALSE,
    TRUE,
    TRUE,
    1,
    NULL,
    NULL,
    NULL,
    NULL,
    '[{"value":"WASHING_MACHINE","label":"Máy giặt"},{"value":"REFRIGERATOR","label":"Tủ lạnh"},{"value":"DRYER","label":"Máy sấy"},{"value":"DISHWASHER","label":"Máy rửa chén"}]'::jsonb,
    'system-seed',
    'system-seed'
FROM service_categories sc WHERE sc.code = 'APPLIANCE_REPAIR'
ON CONFLICT (category_id, code) DO NOTHING;

INSERT INTO service_category_fields (
    id, category_id, code, label, help_text, field_type, required, filterable, active,
    display_order, unit, min_value, max_value, max_length, options, created_by, updated_by
)
SELECT
    '31111111-1111-4111-8111-111111111108',
    sc.id,
    'load_capacity_kg',
    'Khối lượng giặt tối đa',
    'Khối lượng lồng giặt tối đa áp dụng (kg)',
    'NUMBER',
    FALSE,
    TRUE,
    TRUE,
    2,
    'kg',
    5,
    25,
    NULL,
    '[]'::jsonb,
    'system-seed',
    'system-seed'
FROM service_categories sc WHERE sc.code = 'APPLIANCE_REPAIR'
ON CONFLICT (category_id, code) DO NOTHING;

INSERT INTO service_category_fields (
    id, category_id, code, label, help_text, field_type, required, filterable, active,
    display_order, unit, min_value, max_value, max_length, options, created_by, updated_by
)
SELECT
    '31111111-1111-4111-8111-111111111109',
    sc.id,
    'inverter_supported',
    'Hỗ trợ công nghệ Inverter',
    'Hỗ trợ bo mạch biến tần Inverter',
    'BOOLEAN',
    FALSE,
    TRUE,
    TRUE,
    3,
    NULL,
    NULL,
    NULL,
    NULL,
    '[]'::jsonb,
    'system-seed',
    'system-seed'
FROM service_categories sc WHERE sc.code = 'APPLIANCE_REPAIR'
ON CONFLICT (category_id, code) DO NOTHING;
