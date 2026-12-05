ALTER TABLE bookings ADD COLUMN IF NOT EXISTS issue_media_ids JSONB NOT NULL DEFAULT '[]'::jsonb;
ALTER TABLE service_requests ADD COLUMN IF NOT EXISTS issue_media_ids JSONB NOT NULL DEFAULT '[]'::jsonb;
