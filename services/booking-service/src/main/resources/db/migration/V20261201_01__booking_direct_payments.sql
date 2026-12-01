CREATE TABLE booking_payments (
    id UUID PRIMARY KEY,
    booking_id UUID NOT NULL REFERENCES bookings(id),
    service_request_id UUID REFERENCES service_requests(id),
    quotation_id UUID REFERENCES quotations(id),
    refund_of UUID REFERENCES booking_payments(id),
    amount BIGINT NOT NULL CHECK (amount > 0),
    method VARCHAR(16) NOT NULL CHECK (method IN ('CASH', 'BANK_TRANSFER')),
    reference VARCHAR(160),
    confirmed_by VARCHAR(255) NOT NULL,
    confirmed_at TIMESTAMP WITH TIME ZONE NOT NULL,
    operation_id UUID NOT NULL,
    UNIQUE (booking_id, operation_id)
);
CREATE INDEX booking_payments_history_idx ON booking_payments (booking_id, confirmed_at);
