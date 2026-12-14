-- The lock must exist even when no warranty has arrived yet.
CREATE TABLE warranty_refund_receipts (
    order_line_id UUID PRIMARY KEY,
    order_id UUID NOT NULL,
    refund_state TEXT
);
