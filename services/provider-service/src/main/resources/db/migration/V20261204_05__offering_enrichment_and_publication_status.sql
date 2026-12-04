ALTER TABLE service_offerings
    ADD COLUMN IF NOT EXISTS publication_status VARCHAR(20),
    ADD COLUMN IF NOT EXISTS short_description VARCHAR(300),
    ADD COLUMN IF NOT EXISTS included_work TEXT,
    ADD COLUMN IF NOT EXISTS excluded_work TEXT,
    ADD COLUMN IF NOT EXISTS preparation_notes TEXT,
    ADD COLUMN IF NOT EXISTS thumbnail_media_id UUID,
    ADD COLUMN IF NOT EXISTS thumbnail_url VARCHAR(500),
    ADD COLUMN IF NOT EXISTS gallery_media JSONB NOT NULL DEFAULT '[]'::jsonb;

UPDATE service_offerings
SET publication_status = CASE WHEN active THEN 'PUBLISHED' ELSE 'INACTIVE' END
WHERE publication_status IS NULL;

ALTER TABLE service_offerings
    ALTER COLUMN publication_status SET NOT NULL,
    ALTER COLUMN publication_status SET DEFAULT 'DRAFT';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_offering_publication_status') THEN
        ALTER TABLE service_offerings
            ADD CONSTRAINT chk_offering_publication_status
            CHECK (publication_status IN ('DRAFT', 'PUBLISHED', 'INACTIVE'));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_offering_publication_active_sync') THEN
        ALTER TABLE service_offerings
            ADD CONSTRAINT chk_offering_publication_active_sync
            CHECK (active = (publication_status = 'PUBLISHED'));
    END IF;
END $$;
