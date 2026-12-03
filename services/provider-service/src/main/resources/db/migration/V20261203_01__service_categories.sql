CREATE TABLE IF NOT EXISTS service_categories (
    id UUID PRIMARY KEY,
    code VARCHAR(50) NOT NULL UNIQUE,
    name VARCHAR(120) NOT NULL,
    description VARCHAR(500),
    thumbnail_media_id UUID,
    thumbnail_url VARCHAR(500),
    icon_name VARCHAR(60),
    display_order INT NOT NULL DEFAULT 0,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    requires_qualification BOOLEAN NOT NULL DEFAULT FALSE,
    min_workmanship_days INT NOT NULL DEFAULT 7,
    max_workmanship_days INT NOT NULL DEFAULT 90,
    default_workmanship_days INT NOT NULL DEFAULT 30,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_by VARCHAR(100),
    updated_by VARCHAR(100)
);

CREATE INDEX IF NOT EXISTS idx_service_categories_active_order
    ON service_categories (active, display_order, name);

ALTER TABLE service_categories
    ALTER COLUMN created_at SET DEFAULT NOW(),
    ALTER COLUMN updated_at SET DEFAULT NOW();

INSERT INTO service_categories (
    id, code, name, description, icon_name, display_order, active,
    requires_qualification, min_workmanship_days, max_workmanship_days, default_workmanship_days,
    created_at, updated_at, created_by, updated_by
) VALUES
    ('11111111-1111-4111-8111-111111111101', 'AC_CLEANING_MAINTENANCE',
     'Vệ sinh & Bảo dưỡng máy lạnh', 'Vệ sinh, bảo dưỡng định kỳ máy lạnh dân dụng',
     'wind', 1, TRUE, FALSE, 0, 30, 14, NOW(), NOW(), 'system-seed', 'system-seed'),
    ('11111111-1111-4111-8111-111111111102', 'AC_REPAIR_INSTALL',
     'Sửa chữa & Lắp đặt máy lạnh', 'Kiểm tra, sửa chữa, nạp gas và lắp đặt máy lạnh',
     'wrench', 2, TRUE, TRUE, 7, 90, 30, NOW(), NOW(), 'system-seed', 'system-seed'),
    ('11111111-1111-4111-8111-111111111103', 'ELECTRICAL_REPAIR',
     'Sửa chữa điện dân dụng', 'Xử lý sự cố điện, ổ cắm, aptomat và chiếu sáng',
     'zap', 3, TRUE, TRUE, 7, 90, 30, NOW(), NOW(), 'system-seed', 'system-seed'),
    ('11111111-1111-4111-8111-111111111104', 'PLUMBING',
     'Sửa chữa ống nước', 'Sửa chữa rò rỉ, thông tắc và thay thế thiết bị nước',
     'droplets', 4, TRUE, FALSE, 7, 90, 30, NOW(), NOW(), 'system-seed', 'system-seed'),
    ('11111111-1111-4111-8111-111111111105', 'APPLIANCE_REPAIR',
     'Sửa chữa thiết bị gia dụng', 'Sửa chữa tủ lạnh, máy giặt, lò vi sóng và thiết bị gia dụng',
     'refrigerator', 5, TRUE, FALSE, 7, 90, 30, NOW(), NOW(), 'system-seed', 'system-seed'),
    ('11111111-1111-4111-8111-111111111106', 'WATER_HEATER_GAS',
     'Máy nước nóng & Thiết bị gas', 'Lắp đặt, bảo trì và sửa chữa máy nước nóng, bếp gas',
     'flame', 6, TRUE, TRUE, 7, 90, 30, NOW(), NOW(), 'system-seed', 'system-seed')
ON CONFLICT (code) DO NOTHING;
