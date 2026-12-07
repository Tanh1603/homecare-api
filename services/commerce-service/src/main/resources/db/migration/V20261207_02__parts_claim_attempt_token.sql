ALTER TABLE parts_claim_operations
    ADD COLUMN IF NOT EXISTS last_attempt_token VARCHAR(64);
