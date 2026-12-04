CREATE EXTENSION IF NOT EXISTS unaccent;

CREATE INDEX IF NOT EXISTS idx_service_offerings_pub_cat_price
    ON service_offerings (publication_status, category, price_type, base_price);

CREATE INDEX IF NOT EXISTS idx_service_offerings_attributes_gin
    ON service_offerings USING GIN (attributes);

CREATE INDEX IF NOT EXISTS idx_service_coverage_areas_active_loc
    ON service_coverage_areas (active, level, location_code, service_offering_id);
