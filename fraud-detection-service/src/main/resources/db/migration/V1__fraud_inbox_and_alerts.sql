-- Inbox deduplication: ensures at-least-once Kafka redelivery never double-counts observations or alerts.
CREATE TABLE inbox_events (
    event_id UUID PRIMARY KEY,
    event_type VARCHAR(100) NOT NULL CHECK (btrim(event_type) <> ''),
    received_at TIMESTAMPTZ NOT NULL
);

-- Local projection of customer transfers owned by fraud-detection-service for sliding-window rules.
CREATE TABLE transfer_observations (
    event_id UUID PRIMARY KEY REFERENCES inbox_events (event_id),
    transaction_id UUID NOT NULL,
    from_customer_id UUID NOT NULL,
    from_account_id UUID NOT NULL,
    to_customer_id UUID NOT NULL,
    to_account_id UUID NOT NULL,
    amount NUMERIC NOT NULL CHECK (amount > 0),
    currency VARCHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    occurred_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_transfer_observations_customer_time
    ON transfer_observations (from_customer_id, occurred_at DESC);

CREATE TABLE fraud_alerts (
    id UUID PRIMARY KEY,
    event_id UUID NOT NULL REFERENCES inbox_events (event_id),
    transaction_id UUID NOT NULL,
    customer_id UUID NOT NULL,
    from_account_id UUID NOT NULL,
    to_account_id UUID NOT NULL,
    rule_code VARCHAR(50) NOT NULL CHECK (rule_code IN ('HIGH_AMOUNT', 'HIGH_VELOCITY', 'MANY_RECIPIENTS')),
    severity VARCHAR(20) NOT NULL CHECK (severity IN ('MEDIUM', 'HIGH')),
    details VARCHAR(500) NOT NULL CHECK (btrim(details) <> ''),
    occurred_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_fraud_alerts_event_rule UNIQUE (event_id, rule_code)
);

CREATE INDEX idx_fraud_alerts_customer_created_at
    ON fraud_alerts (customer_id, created_at DESC);
