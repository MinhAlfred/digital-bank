-- Transactional outbox: rows are inserted in the same transaction as the business change and relayed to Kafka
-- afterwards. Delivery is at-least-once, so consumers must deduplicate on the event id.
CREATE TABLE outbox_events (
    id UUID PRIMARY KEY,
    aggregate_type VARCHAR(50) NOT NULL CHECK (btrim(aggregate_type) <> ''),
    aggregate_id UUID NOT NULL,
    event_type VARCHAR(100) NOT NULL CHECK (btrim(event_type) <> ''),
    topic VARCHAR(200) NOT NULL CHECK (btrim(topic) <> ''),
    event_key VARCHAR(200) NOT NULL CHECK (btrim(event_key) <> ''),
    payload JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    -- Doubles as the claim lease: a relay that dies mid-publish simply lets this time pass.
    next_attempt_at TIMESTAMPTZ NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    published_at TIMESTAMPTZ,
    last_error VARCHAR(500)
);

-- Partial index keeps the relay query cheap regardless of how many published rows accumulate.
CREATE INDEX idx_outbox_events_pending ON outbox_events (next_attempt_at, created_at, id)
WHERE published_at IS NULL;
