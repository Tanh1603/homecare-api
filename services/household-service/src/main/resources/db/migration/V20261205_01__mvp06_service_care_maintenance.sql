ALTER TABLE care_records
    ADD COLUMN source VARCHAR(32),
    ADD COLUMN provider_name_snapshot VARCHAR(255),
    ADD COLUMN service_category_code_snapshot VARCHAR(100),
    ADD COLUMN service_category_name_snapshot VARCHAR(255),
    ADD COLUMN maintenance_schedule_id UUID,
    ADD COLUMN schedule_occurrence_due_on DATE;

UPDATE care_records
SET source = CASE WHEN booking_id IS NULL THEN 'SELF_REPORTED' ELSE 'BOOKING_VERIFIED' END
WHERE source IS NULL;

ALTER TABLE care_records
    ALTER COLUMN source SET NOT NULL,
    ALTER COLUMN source SET DEFAULT 'SELF_REPORTED',
    ADD CONSTRAINT chk_care_records_source
        CHECK (source IN ('BOOKING_VERIFIED', 'SELF_REPORTED')),
    ADD CONSTRAINT fk_care_records_maintenance_schedule
        FOREIGN KEY (maintenance_schedule_id) REFERENCES maintenance_schedules(id) ON DELETE SET NULL;

CREATE UNIQUE INDEX uq_care_record_schedule_occurrence
    ON care_records (maintenance_schedule_id, schedule_occurrence_due_on)
    WHERE maintenance_schedule_id IS NOT NULL AND schedule_occurrence_due_on IS NOT NULL;

CREATE INDEX ix_care_records_booking_kind_source
    ON care_records (booking_id, kind, source);

ALTER TABLE maintenance_schedules
    ADD COLUMN reminder_lead_time_days SMALLINT NOT NULL DEFAULT 7,
    ADD COLUMN last_completed_occurrence_due_on DATE,
    ADD CONSTRAINT chk_maintenance_reminder_lead_time
        CHECK (reminder_lead_time_days BETWEEN 1 AND 365);

CREATE INDEX ix_maintenance_schedule_reminder_due
    ON maintenance_schedules (status, reminder_enabled, notified_at, due_on);
