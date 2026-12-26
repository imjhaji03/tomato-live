-- pickup longitude, latitude, search radius in meters
WITH pickup AS (SELECT tomato.geo_point(?, ?) AS point)
SELECT l.rider_id, public.ST_Distance(l.position, p.point) AS meters
FROM tomato.rider_locations l
JOIN tomato.riders r ON r.actor_id = l.rider_id
JOIN tomato.actors a ON a.id = r.actor_id
CROSS JOIN pickup p
WHERE a.enabled AND r.available
  AND l.received_at > statement_timestamp() - interval '60 seconds'
  AND public.ST_DWithin(l.position, p.point, ?)
  AND EXISTS (
      SELECT FROM tomato.rider_slots s
      WHERE s.rider_id = l.rider_id AND NOT EXISTS (
          SELECT FROM tomato.delivery_offers o
          WHERE o.rider_id = s.rider_id AND o.slot_no = s.slot_no AND o.released_at IS NULL))
ORDER BY meters, l.rider_id
LIMIT 20
