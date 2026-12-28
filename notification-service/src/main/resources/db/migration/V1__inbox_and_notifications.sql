-- Inbox: one row per Kafka event already handled. The primary key makes redelivery (the outbox relay is
-- at-least-once) harmless, because the business effect is only applied by whoever inserts the row first.
CREATE TABLE inbox_events (
    event_id UUID PRIMARY KEY,
    event_type VARCHAR(100) NOT NULL CHECK (btrim(event_type) <> ''),
    received_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE notifications (
    id UUID PRIMARY KEY,
    event_id UUID NOT NULL REFERENCES inbox_events (event_id),
    customer_id UUID NOT NULL,
    notification_type VARCHAR(50) NOT NULL CHECK (btrim(notification_type) <> ''),
    message VARCHAR(500) NOT NULL CHECK (btrim(message) <> ''),
    created_at TIMESTAMPTZ NOT NULL,
    -- A customer transferring between their own accounts is both sender and receiver of the same event.
    CONSTRAINT uq_notifications_event_customer_type UNIQUE (event_id, customer_id, notification_type)
);

CREATE INDEX idx_notifications_customer_created_at ON notifications (customer_id, created_at DESC);
