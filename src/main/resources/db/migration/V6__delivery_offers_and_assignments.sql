-- One immutable identity throughout reservation, assignment and release.
CREATE TABLE tomato.delivery_offers (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id uuid NOT NULL REFERENCES tomato.orders(id) ON DELETE RESTRICT,
    rider_id uuid NOT NULL REFERENCES tomato.riders(actor_id) ON DELETE RESTRICT,
    slot_no smallint NOT NULL,
    attempt integer NOT NULL,
    status text NOT NULL DEFAULT 'PENDING',
    offered_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    expires_at timestamptz NOT NULL DEFAULT statement_timestamp() + interval '30 seconds',
    accepted_at timestamptz,
    picked_up_at timestamptz,
    released_at timestamptz,
    release_reason text,
    -- MATCH SIMPLE stops referencing retired slots after release.
    active_slot smallint GENERATED ALWAYS AS
        (CASE WHEN released_at IS NULL THEN slot_no END) STORED,
    requires_dispatch boolean GENERATED ALWAYS AS
        (CASE WHEN released_at IS NULL THEN true END) STORED,
    CONSTRAINT offer_slot FOREIGN KEY (rider_id, active_slot)
        REFERENCES tomato.rider_slots(rider_id, slot_no) ON DELETE RESTRICT,
    CONSTRAINT offer_open_order FOREIGN KEY (order_id, requires_dispatch)
        REFERENCES tomato.orders(id, dispatchable) ON DELETE RESTRICT,
    CONSTRAINT offer_attempt CHECK (attempt > 0 AND slot_no > 0),
    CONSTRAINT offer_deadline CHECK (expires_at > offered_at),
    CONSTRAINT offer_acceptance CHECK (accepted_at IS NULL OR
        (accepted_at >= offered_at AND accepted_at < expires_at)),
    CONSTRAINT offer_pickup CHECK (picked_up_at IS NULL OR
        (accepted_at IS NOT NULL AND picked_up_at >= accepted_at)),
    CONSTRAINT offer_release CHECK (
        (released_at IS NULL) = (release_reason IS NULL)
        AND released_at >= coalesce(picked_up_at, accepted_at, offered_at)),
    CONSTRAINT offer_lifecycle CHECK (
        (status = 'PENDING' AND accepted_at IS NULL AND released_at IS NULL)
        OR (status = 'EXPIRED' AND accepted_at IS NULL AND released_at IS NOT NULL
            AND released_at >= expires_at AND release_reason = 'EXPIRED')
        OR (status = 'CANCELLED' AND accepted_at IS NULL AND released_at IS NOT NULL
            AND release_reason = 'CANCELLED')
        OR (status = 'ACCEPTED' AND accepted_at IS NOT NULL
            AND (released_at IS NULL OR release_reason = 'CANCELLED'
                OR (release_reason = 'DELIVERED' AND picked_up_at IS NOT NULL))))
);

-- Accepted rows retain order exclusivity even after completion.
CREATE UNIQUE INDEX one_offer_or_assignment ON tomato.delivery_offers (order_id)
    WHERE status IN ('PENDING','ACCEPTED');
CREATE UNIQUE INDEX one_occupant_per_slot ON tomato.delivery_offers (rider_id, slot_no)
    WHERE released_at IS NULL;
CREATE INDEX rider_pending ON tomato.delivery_offers (rider_id, expires_at) WHERE status = 'PENDING';
CREATE INDEX offers_due ON tomato.delivery_offers (expires_at, id) WHERE status = 'PENDING';
CREATE INDEX order_attempts ON tomato.delivery_offers (order_id, attempt);

CREATE FUNCTION tomato.guard_offer() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' THEN
            RAISE EXCEPTION 'An offer must reserve a slot first' USING ERRCODE = '23514';
        END IF;
    ELSIF TG_OP = 'DELETE' OR OLD.released_at IS NOT NULL
        OR (NEW.id, NEW.order_id, NEW.rider_id, NEW.slot_no, NEW.attempt, NEW.offered_at, NEW.expires_at)
           IS DISTINCT FROM
           (OLD.id, OLD.order_id, OLD.rider_id, OLD.slot_no, OLD.attempt, OLD.offered_at, OLD.expires_at)
        OR (OLD.accepted_at IS NOT NULL AND NEW.accepted_at IS DISTINCT FROM OLD.accepted_at)
        OR (OLD.picked_up_at IS NOT NULL AND NEW.picked_up_at IS DISTINCT FROM OLD.picked_up_at) THEN
        RAISE EXCEPTION 'Offer identity and recorded milestones are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER guard_offer BEFORE INSERT OR UPDATE OR DELETE ON tomato.delivery_offers
    FOR EACH ROW EXECUTE FUNCTION tomato.guard_offer();

CREATE VIEW tomato.delivery_assignments AS
SELECT order_id, id AS offer_id, rider_id, slot_no, accepted_at AS assigned_at,
       picked_up_at, released_at, release_reason
FROM tomato.delivery_offers WHERE status = 'ACCEPTED'
WITH LOCAL CHECK OPTION;
