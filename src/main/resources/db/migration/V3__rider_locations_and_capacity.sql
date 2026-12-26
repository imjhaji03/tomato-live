CREATE TABLE tomato.rider_locations (
    rider_id uuid PRIMARY KEY REFERENCES tomato.riders(actor_id) ON DELETE CASCADE,
    position public.geography(Point,4326) NOT NULL,
    received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    device_at timestamptz,
    CONSTRAINT location_point CHECK (NOT public.ST_IsEmpty(position::public.geometry))
);
CREATE INDEX rider_position_gist ON tomato.rider_locations USING gist (position);
CREATE INDEX rider_freshness ON tomato.rider_locations (received_at);

-- Capacity is a constrained copy of the parent value, never a mutable occupancy count.
CREATE TABLE tomato.rider_slots (
    rider_id uuid NOT NULL,
    slot_no smallint NOT NULL,
    capacity smallint NOT NULL,
    PRIMARY KEY (rider_id, slot_no),
    FOREIGN KEY (rider_id, capacity) REFERENCES tomato.riders(actor_id, capacity)
        ON UPDATE CASCADE ON DELETE CASCADE,
    CONSTRAINT slot_in_capacity CHECK (slot_no BETWEEN 1 AND capacity)
);

CREATE FUNCTION tomato.resize_slots() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_WHEN = 'BEFORE' THEN
        -- V6's live-slot FK blocks removal while an offer or assignment holds the slot.
        DELETE FROM tomato.rider_slots WHERE rider_id = OLD.actor_id AND slot_no > NEW.capacity;
    ELSE
        INSERT INTO tomato.rider_slots (rider_id, slot_no, capacity)
        SELECT NEW.actor_id, n, NEW.capacity
        FROM generate_series(1, NEW.capacity) n
        ON CONFLICT (rider_id, slot_no) DO NOTHING;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER shrink_slots BEFORE UPDATE OF capacity ON tomato.riders
    FOR EACH ROW WHEN (NEW.capacity < OLD.capacity) EXECUTE FUNCTION tomato.resize_slots();
CREATE TRIGGER provision_slots AFTER INSERT OR UPDATE OF capacity ON tomato.riders
    FOR EACH ROW EXECUTE FUNCTION tomato.resize_slots();
