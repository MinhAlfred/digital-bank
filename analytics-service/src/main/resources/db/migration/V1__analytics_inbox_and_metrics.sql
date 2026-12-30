-- Inbox deduplication: guarantees Kafka redelivery never double-counts transaction metrics.
CREATE TABLE inbox_events (
    event_id UUID PRIMARY KEY,
    event_type VARCHAR(100) NOT NULL CHECK (btrim(event_type) <> ''),
    received_at TIMESTAMPTZ NOT NULL
);

-- Hourly UTC aggregates by currency, keyed on event time so catch-up replays land in their true bucket.
CREATE TABLE transfer_metrics_hourly (
    bucket_start TIMESTAMPTZ NOT NULL,
    currency VARCHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    success_count BIGINT NOT NULL DEFAULT 0 CHECK (success_count >= 0),
    failure_count BIGINT NOT NULL DEFAULT 0 CHECK (failure_count >= 0),
    total_amount NUMERIC(30, 4) NOT NULL DEFAULT 0 CHECK (total_amount >= 0),
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT pk_transfer_metrics_hourly PRIMARY KEY (bucket_start, currency)
);

CREATE TABLE transfer_failure_reasons_hourly (
    bucket_start TIMESTAMPTZ NOT NULL,
    currency VARCHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    error_code VARCHAR(100) NOT NULL CHECK (btrim(error_code) <> ''),
    failure_count BIGINT NOT NULL DEFAULT 0 CHECK (failure_count >= 0),
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT pk_transfer_failure_reasons_hourly PRIMARY KEY (bucket_start, currency, error_code)
);
