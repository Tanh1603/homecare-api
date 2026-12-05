ALTER TABLE care_records
    ADD COLUMN self_reported_at TIMESTAMPTZ,
    ADD COLUMN self_reported_next_due_on DATE;

UPDATE care_records
SET self_reported_at = occurred_at
WHERE source = 'SELF_REPORTED'
  AND self_reported_at IS NULL;
