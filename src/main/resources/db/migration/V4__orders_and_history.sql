-- Unscaled contract amounts. Reject unsupported precision rather than rounding.
CREATE DOMAIN tomato.amount AS numeric
    CONSTRAINT positive_finite_amount CHECK (
        VALUE > 0 AND VALUE < 1000000000000000000 AND VALUE = trunc(VALUE, 6)
    );

CREATE DOMAIN tomato.order_state AS text
    CONSTRAINT known_order_state CHECK (VALUE IN
        ('PLACED','ACCEPTED','READY','PICKED_UP','DELIVERED','CANCELLED'));

CREATE TABLE tomato.orders (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id uuid NOT NULL,
    customer_role text GENERATED ALWAYS AS ('CUSTOMER'::text) STORED,
    restaurant_id uuid NOT NULL REFERENCES tomato.restaurants(actor_id) ON DELETE RESTRICT,
    pickup public.geography(Point,4326) NOT NULL,
    destination public.geography(Point,4326) NOT NULL,
    total tomato.amount NOT NULL,
    status tomato.order_state NOT NULL DEFAULT 'PLACED',
    idempotency_key text NOT NULL,
    request_hash bytea NOT NULL,
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    promised_at timestamptz,
    cancelled_at timestamptz,
    cancelled_by uuid REFERENCES tomato.actors(id) ON DELETE RESTRICT,
    cancellation_reason text,
    dispatchable boolean GENERATED ALWAYS AS (status IN ('READY','PICKED_UP')) STORED,
    FOREIGN KEY (customer_id, customer_role) REFERENCES tomato.actors(id, role) ON DELETE RESTRICT,
    CONSTRAINT order_customer_key UNIQUE (customer_id, idempotency_key),
    CONSTRAINT order_key_format CHECK (octet_length(idempotency_key) BETWEEN 1 AND 256
        AND btrim(idempotency_key) <> ''),
    CONSTRAINT order_hash_size CHECK (octet_length(request_hash) = 32),
    CONSTRAINT order_point CHECK (NOT public.ST_IsEmpty(pickup::public.geometry)
        AND NOT public.ST_IsEmpty(destination::public.geometry)),
    CONSTRAINT order_version CHECK (version > 0),
    CONSTRAINT order_times CHECK (updated_at >= created_at AND promised_at >= created_at),
    CONSTRAINT order_cancellation CHECK (
        (status = 'CANCELLED' AND cancelled_at IS NOT NULL AND cancelled_at >= created_at
            AND nullif(btrim(cancellation_reason),'') IS NOT NULL)
        OR (status <> 'CANCELLED' AND cancelled_at IS NULL AND cancelled_by IS NULL
            AND cancellation_reason IS NULL)),
    UNIQUE (id, total),
    UNIQUE (id, dispatchable)
);
CREATE INDEX customer_orders ON tomato.orders (customer_id, created_at DESC, id);
CREATE INDEX restaurant_orders ON tomato.orders (restaurant_id, created_at DESC, id);
CREATE INDEX orders_by_status ON tomato.orders (status, updated_at, id);

CREATE FUNCTION tomato.revise_order() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.customer_id, NEW.idempotency_key, NEW.request_hash, NEW.total, NEW.created_at)
        IS DISTINCT FROM
       (OLD.id, OLD.customer_id, OLD.idempotency_key, OLD.request_hash, OLD.total, OLD.created_at) THEN
        RAISE EXCEPTION 'Creation identity and amount are immutable' USING ERRCODE = '23514';
    END IF;
    NEW.version := OLD.version + 1;
    NEW.updated_at := clock_timestamp();
    RETURN NEW;
END;
$$;
CREATE TRIGGER revise_order BEFORE UPDATE ON tomato.orders
    FOR EACH ROW EXECUTE FUNCTION tomato.revise_order();

CREATE TABLE tomato.order_history (
    order_id uuid NOT NULL REFERENCES tomato.orders(id) ON DELETE RESTRICT,
    version bigint NOT NULL,
    previous_status tomato.order_state,
    new_status tomato.order_state NOT NULL,
    actor_id uuid REFERENCES tomato.actors(id) ON DELETE RESTRICT,
    changed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    reason text,
    correlation_id varchar(64),
    PRIMARY KEY (order_id, version),
    CONSTRAINT history_transition CHECK (
        (version = 1 AND previous_status IS NULL AND new_status = 'PLACED') OR
        (version > 1 AND previous_status IS NOT NULL AND previous_status <> new_status))
);

CREATE FUNCTION tomato.reject_audit_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Audit rows are append-only' USING ERRCODE = '55000';
END;
$$;
CREATE TRIGGER history_append_only BEFORE UPDATE OR DELETE ON tomato.order_history
    FOR EACH ROW EXECUTE FUNCTION tomato.reject_audit_change();

-- Record evidence-backed operational classifications without storing chat transcripts.
CREATE TABLE tomato.delay_classifications (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id uuid NOT NULL REFERENCES tomato.orders(id) ON DELETE RESTRICT,
    reason_code varchar(64) NOT NULL,
    observed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT delay_reason CHECK (btrim(reason_code) <> '')
);
CREATE INDEX delays_by_order ON tomato.delay_classifications (order_id, observed_at DESC);
