-- Only final outcomes are inserted. The APPLIED row itself is the payment effect.
CREATE TABLE tomato.payment_events (
    provider_event_id text PRIMARY KEY,
    event_type varchar(100) NOT NULL,
    order_id uuid NOT NULL REFERENCES tomato.orders(id) ON DELETE RESTRICT,
    amount tomato.amount NOT NULL,
    payload_hash bytea NOT NULL,
    received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    processed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    outcome text NOT NULL,
    reason_code varchar(64),
    applied_total numeric GENERATED ALWAYS AS
        (CASE WHEN outcome = 'APPLIED' THEN amount END) STORED,
    CONSTRAINT payment_identity CHECK (octet_length(provider_event_id) BETWEEN 1 AND 256
        AND btrim(provider_event_id) <> '' AND btrim(event_type) <> ''),
    CONSTRAINT payment_hash_size CHECK (octet_length(payload_hash) = 32),
    CONSTRAINT payment_outcome CHECK (outcome IN ('APPLIED','REJECTED','IGNORED')
        AND (outcome <> 'APPLIED' OR event_type = 'payment.succeeded')),
    CONSTRAINT payment_times CHECK (processed_at >= received_at),
    CONSTRAINT payment_matches_total FOREIGN KEY (order_id, applied_total)
        REFERENCES tomato.orders(id, total) ON DELETE RESTRICT
);
CREATE UNIQUE INDEX one_payment_per_order ON tomato.payment_events (order_id) WHERE outcome = 'APPLIED';
CREATE INDEX payment_audit ON tomato.payment_events (order_id, received_at);
CREATE TRIGGER payments_append_only BEFORE UPDATE OR DELETE ON tomato.payment_events
    FOR EACH ROW EXECUTE FUNCTION tomato.reject_audit_change();
