-- Validate raw longitude/latitude before PostGIS can normalize out-of-range input.
CREATE FUNCTION tomato.geo_point(lon double precision, lat double precision)
RETURNS public.geography LANGUAGE plpgsql IMMUTABLE STRICT PARALLEL SAFE AS $$
BEGIN
    IF lon NOT BETWEEN -180 AND 180 OR lat NOT BETWEEN -90 AND 90 THEN
        RAISE EXCEPTION 'Coordinates outside WGS84 bounds' USING ERRCODE = '22023';
    END IF;
    RETURN public.ST_Point(lon, lat, 4326)::public.geography;
END;
$$;

CREATE TABLE tomato.actors (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    role text NOT NULL,
    enabled boolean NOT NULL DEFAULT true,
    evaluation boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT actor_role CHECK (role IN ('CUSTOMER','RESTAURANT','RIDER','ADMIN')),
    UNIQUE (id, role)
);

CREATE TABLE tomato.restaurants (
    actor_id uuid PRIMARY KEY,
    role text GENERATED ALWAYS AS ('RESTAURANT'::text) STORED,
    location public.geography(Point,4326) NOT NULL,
    CONSTRAINT restaurant_point CHECK (NOT public.ST_IsEmpty(location::public.geometry)),
    FOREIGN KEY (actor_id, role) REFERENCES tomato.actors(id, role) ON DELETE RESTRICT
);

CREATE TABLE tomato.riders (
    actor_id uuid PRIMARY KEY,
    role text GENERATED ALWAYS AS ('RIDER'::text) STORED,
    capacity smallint NOT NULL,
    available boolean NOT NULL DEFAULT false,
    CONSTRAINT rider_capacity CHECK (capacity > 0),
    FOREIGN KEY (actor_id, role) REFERENCES tomato.actors(id, role) ON DELETE RESTRICT,
    UNIQUE (actor_id, capacity)
);
