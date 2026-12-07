CREATE TABLE IF NOT EXISTS parts_claim_operations (
    operation_id VARCHAR(128) PRIMARY KEY,
    order_line_id UUID NOT NULL REFERENCES order_lines(id),
    booking_id UUID,
    target_device_id UUID,
    quantity INTEGER NOT NULL,
    status VARCHAR(24) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_parts_claim_ops_line
    ON parts_claim_operations(order_line_id);
