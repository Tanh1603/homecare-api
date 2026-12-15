CREATE TABLE IF NOT EXISTS review_rating_aggregates (
    target_type VARCHAR(40) NOT NULL,
    target_id UUID NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    rating_avg DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    review_count INTEGER NOT NULL DEFAULT 0,
    calculated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (target_type, target_id)
);

CREATE TABLE IF NOT EXISTS review_outbox_events (
    id UUID PRIMARY KEY,
    aggregate_type VARCHAR(40) NOT NULL,
    aggregate_id UUID NOT NULL,
    routing_key VARCHAR(120) NOT NULL,
    payload_json TEXT NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    retry_count INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    published_at TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS idx_review_outbox_pending
    ON review_outbox_events (status, next_attempt_at, created_at);

CREATE INDEX IF NOT EXISTS idx_reviews_target_status_rating_created
    ON reviews (target_type, target_id, status, rating, created_at DESC);
