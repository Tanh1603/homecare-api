ALTER TABLE booking_work_evidence ADD COLUMN IF NOT EXISTS media_id UUID;
ALTER TABLE dispute_evidence ADD COLUMN IF NOT EXISTS media_id UUID;
