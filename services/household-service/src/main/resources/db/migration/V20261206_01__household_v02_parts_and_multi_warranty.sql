CREATE TABLE IF NOT EXISTS device_linked_part_orders (
    id UUID PRIMARY KEY,
    device_id UUID NOT NULL,
    order_id UUID NOT NULL,
    order_line_id UUID NOT NULL,
    product_id UUID,
    product_name VARCHAR(255),
    delivered_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_device_linked_part_order UNIQUE (device_id, order_line_id)
);

CREATE INDEX IF NOT EXISTS idx_device_linked_part_orders_device
    ON device_linked_part_orders (device_id, delivered_at DESC);
