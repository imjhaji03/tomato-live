-- NULL metadata preserves legacy offers and their normal-radius acceptance fallback.
ALTER TABLE tomato.delivery_offers
    ADD COLUMN search_radius_meters double precision,
    ADD COLUMN reservation_distance_meters double precision,
    ADD CONSTRAINT offer_search_radius CHECK (
        (search_radius_meters IS NULL AND reservation_distance_meters IS NULL)
        OR (search_radius_meters IS NOT NULL AND reservation_distance_meters IS NOT NULL
            AND search_radius_meters > 0 AND search_radius_meters < 'Infinity'::double precision
            AND reservation_distance_meters >= 0 AND reservation_distance_meters <= search_radius_meters)
    );

CREATE OR REPLACE FUNCTION tomato.guard_offer() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' THEN
            RAISE EXCEPTION 'An offer must reserve a slot first' USING ERRCODE = '23514';
        END IF;
    ELSIF TG_OP = 'DELETE' OR OLD.released_at IS NOT NULL
        OR (NEW.id, NEW.order_id, NEW.rider_id, NEW.slot_no, NEW.attempt, NEW.offered_at, NEW.expires_at, NEW.search_radius_meters, NEW.reservation_distance_meters)
           IS DISTINCT FROM
           (OLD.id, OLD.order_id, OLD.rider_id, OLD.slot_no, OLD.attempt, OLD.offered_at, OLD.expires_at, OLD.search_radius_meters, OLD.reservation_distance_meters)
        OR (OLD.accepted_at IS NOT NULL AND NEW.accepted_at IS DISTINCT FROM OLD.accepted_at)
        OR (OLD.picked_up_at IS NOT NULL AND NEW.picked_up_at IS DISTINCT FROM OLD.picked_up_at) THEN
        RAISE EXCEPTION 'Offer identity and recorded milestones are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

