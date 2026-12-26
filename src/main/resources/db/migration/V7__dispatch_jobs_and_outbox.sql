CREATE TABLE tomato.dispatch_jobs (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id uuid NOT NULL REFERENCES tomato.orders(id) ON DELETE RESTRICT,
    job_type text NOT NULL DEFAULT 'DISPATCH',
    status text NOT NULL DEFAULT 'QUEUED',
    available_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    attempts integer NOT NULL DEFAULT 0,
    failures integer NOT NULL DEFAULT 0,
    max_failures integer NOT NULL DEFAULT 8,
    worker_id varchar(128),
    lease_token uuid,
    lease_until timestamptz,
    last_error varchar(512),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT dispatch_type CHECK (job_type = 'DISPATCH'),
    CONSTRAINT dispatch_status CHECK (status IN ('QUEUED','LEASED','DONE','FAILED','CANCELLED')),
    CONSTRAINT dispatch_attempts CHECK (attempts >= failures AND failures >= 0 AND max_failures > 0),
    CONSTRAINT dispatch_lease CHECK (
        (status = 'LEASED' AND worker_id IS NOT NULL AND btrim(worker_id) <> ''
            AND lease_token IS NOT NULL AND lease_until IS NOT NULL)
        OR (status <> 'LEASED' AND worker_id IS NULL AND lease_token IS NULL AND lease_until IS NULL))
);
CREATE UNIQUE INDEX one_dispatch_per_order ON tomato.dispatch_jobs (order_id)
    WHERE status IN ('QUEUED','LEASED');
CREATE INDEX jobs_due ON tomato.dispatch_jobs (available_at, id) WHERE status = 'QUEUED';
CREATE INDEX jobs_abandoned ON tomato.dispatch_jobs (lease_until, id) WHERE status = 'LEASED';

CREATE TABLE tomato.outbox (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    aggregate_type varchar(64) NOT NULL,
    aggregate_id uuid NOT NULL,
    aggregate_version bigint NOT NULL,
    event_type varchar(128) NOT NULL,
    payload jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    status text NOT NULL DEFAULT 'PENDING',
    retry_count integer NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    published_at timestamptz,
    lease_token uuid,
    lease_until timestamptz,
    last_error varchar(512),
    UNIQUE (aggregate_type, aggregate_id, aggregate_version),
    CONSTRAINT outbox_event CHECK (aggregate_version > 0 AND retry_count >= 0
        AND btrim(aggregate_type) <> '' AND btrim(event_type) <> '' AND jsonb_typeof(payload) = 'object'),
    CONSTRAINT outbox_status CHECK (status IN ('PENDING','LEASED','PUBLISHED','FAILED')
        AND (status = 'PUBLISHED') = (published_at IS NOT NULL)),
    CONSTRAINT outbox_lease CHECK (
        (status = 'LEASED' AND lease_token IS NOT NULL AND lease_until IS NOT NULL)
        OR (status <> 'LEASED' AND lease_token IS NULL AND lease_until IS NULL))
);
CREATE INDEX outbox_due ON tomato.outbox (next_attempt_at, id) WHERE status = 'PENDING';
CREATE INDEX outbox_abandoned ON tomato.outbox (lease_until, id) WHERE status = 'LEASED';
