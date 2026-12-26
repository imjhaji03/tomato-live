-- rider UUID, longitude, latitude, optional device timestamp
INSERT INTO tomato.rider_locations AS current (rider_id, position, device_at)
VALUES (?, tomato.geo_point(?, ?), ?)
ON CONFLICT (rider_id) DO UPDATE
SET position = excluded.position, device_at = coalesce(excluded.device_at, current.device_at),
    received_at = clock_timestamp()
WHERE excluded.device_at IS NULL OR current.device_at IS NULL OR excluded.device_at > current.device_at
RETURNING received_at
