-- Scoped, read-only verification. The manifest contains workload IDs and keys, never credentials.
\getenv batching BATCHING_ENABLED
\getenv pickup BATCHING_PICKUP_METERS
\getenv destination BATCHING_DESTINATION_METERS
\getenv detour BATCHING_DETOUR_METERS
\getenv surge SURGE_ENABLED
\getenv normal_radius DISPATCH_RADIUS_METERS
\getenv max_radius SURGE_MAX_RADIUS_METERS
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
WITH
manifest AS (SELECT :'manifest'::jsonb AS body),
expected AS (
    SELECT (e->>'customer_id')::uuid AS customer_id, e->>'key' AS key, e->>'event_id' AS event_id
    FROM manifest CROSS JOIN LATERAL jsonb_array_elements(body->'orders') e
),
expected_riders AS (
    SELECT (e->>'id')::uuid AS rider_id, (e->>'capacity')::int AS expected_capacity
    FROM manifest CROSS JOIN LATERAL jsonb_array_elements(body->'riders') e
),
orders AS (
    SELECT o.* FROM tomato.orders o JOIN expected e
      ON o.customer_id=e.customer_id AND o.idempotency_key=e.key
),
offers AS (
    SELECT f.* FROM tomato.delivery_offers f JOIN orders o ON o.id=f.order_id
),
occupancy AS (
    -- Include other orders occupying a scoped rider's slots, and other riders who handled a scoped order.
    SELECT f.* FROM tomato.delivery_offers f
    WHERE f.rider_id IN (SELECT rider_id FROM expected_riders UNION SELECT rider_id FROM offers)
),
payments AS (
    SELECT p.* FROM tomato.payment_events p JOIN orders o ON o.id=p.order_id
),
events AS (
    SELECT rider_id, offered_at AS t, 1 AS delta FROM occupancy
    UNION ALL
    SELECT rider_id, released_at, -1 FROM occupancy WHERE released_at IS NOT NULL
),
timeline AS (
    SELECT rider_id,t,sum(sum(delta)) OVER (PARTITION BY rider_id ORDER BY t) AS occupied
    FROM events GROUP BY rider_id,t
),
peaks AS (
    SELECT rider_id,max(occupied) AS peak FROM timeline GROUP BY rider_id
),
ready AS (
    SELECT h.order_id,min(h.changed_at) AS at FROM tomato.order_history h JOIN orders o ON o.id=h.order_id
    WHERE h.new_status='READY' GROUP BY h.order_id
),
offer_times AS (
    SELECT order_id,min(offered_at) AS first_offer,min(accepted_at) AS accepted
    FROM offers GROUP BY order_id
),
dispatch_latency AS (
    SELECT percentile_cont(ARRAY[0.5,0.95,0.99]) WITHIN GROUP (ORDER BY
               extract(epoch FROM first_offer-ready.at)*1000) AS ready_to_offer_ms,
           percentile_cont(ARRAY[0.5,0.95,0.99]) WITHIN GROUP (ORDER BY
               extract(epoch FROM accepted-ready.at)*1000) AS ready_to_accept_ms
    FROM ready JOIN offer_times USING (order_id)
),
violations AS (
    SELECT
        (SELECT count(*) FROM offers WHERE search_radius_meters IS NULL
            OR reservation_distance_meters IS NULL
            OR search_radius_meters NOT IN (:'normal_radius'::double precision,
                CASE WHEN :'surge'::boolean THEN :'max_radius'::double precision ELSE :'normal_radius'::double precision END)
            OR reservation_distance_meters>search_radius_meters) AS invalid_search_radius,
        (SELECT count(*) FROM peaks WHERE :'batching'::boolean AND peak>2) AS batch_overflow,
        (SELECT count(*) FROM offers a JOIN offers b ON a.rider_id=b.rider_id
            AND (a.offered_at,a.id)<(b.offered_at,b.id) AND b.offered_at<coalesce(a.released_at,'infinity')
            JOIN orders x ON x.id=a.order_id JOIN orders y ON y.id=b.order_id
            WHERE :'batching'::boolean AND (a.picked_up_at<=b.offered_at
                OR public.ST_Distance(x.pickup,y.pickup)>:'pickup'::int
                OR public.ST_Distance(x.destination,y.destination)>:'destination'::int
                OR 2*(public.ST_Distance(x.pickup,y.pickup)+public.ST_Distance(x.destination,y.destination))
                    >:'detour'::int)) AS incompatible_pairs,
        (SELECT count(*) FROM (SELECT order_id FROM offers WHERE accepted_at IS NOT NULL
            GROUP BY order_id HAVING count(*)>1) d) AS double_assignments,
        (SELECT count(*) FROM occupancy a JOIN occupancy b ON a.rider_id=b.rider_id AND a.slot_no=b.slot_no
            AND a.id<b.id AND tstzrange(a.offered_at,a.released_at,'[)') &&
                             tstzrange(b.offered_at,b.released_at,'[)')) AS overlapping_slots,
        (SELECT count(*) FROM peaks p JOIN tomato.riders r ON r.actor_id=p.rider_id
            WHERE p.peak>r.capacity) AS capacity_violations,
        (SELECT count(*) FROM (SELECT customer_id,idempotency_key FROM orders
            GROUP BY customer_id,idempotency_key HAVING count(*)>1) d) AS duplicate_keys,
        (SELECT count(*) FROM (SELECT order_id FROM payments WHERE outcome='APPLIED'
            GROUP BY order_id HAVING count(*)>1) d) AS duplicate_payments,
        (SELECT count(*) FROM offers f JOIN orders o ON o.id=f.order_id
            WHERE o.status IN ('DELIVERED','CANCELLED') AND f.released_at IS NULL) AS terminal_unreleased,
        (SELECT count(*) FROM expected_riders e LEFT JOIN tomato.riders r ON r.actor_id=e.rider_id
            WHERE r.capacity IS DISTINCT FROM e.expected_capacity) AS capacity_mismatch,
        (SELECT count(*) FROM offers f WHERE NOT EXISTS(SELECT 1 FROM expected_riders r
            WHERE r.rider_id=f.rider_id)) AS outside_rider_scope
),
result AS (
    SELECT jsonb_build_object(
        'run_id',(SELECT body->>'run_id' FROM manifest),
        'profile',(SELECT body->>'profile' FROM manifest),
        'expected_orders',(SELECT count(*) FROM expected),
        'riders',(SELECT count(*) FROM expected_riders),
        'created',(SELECT count(*) FROM orders),
        'paid',(SELECT count(DISTINCT order_id) FROM payments WHERE outcome='APPLIED'),
        'assigned',(SELECT count(DISTINCT order_id) FROM offers WHERE accepted_at IS NOT NULL),
        'delivered',(SELECT count(*) FROM orders WHERE status='DELIVERED'),
        'waiting',(SELECT count(*) FROM orders WHERE status NOT IN ('DELIVERED','CANCELLED')),
        'cancelled',(SELECT count(*) FROM orders WHERE status='CANCELLED'),
        'failed_jobs',(SELECT count(*) FROM tomato.dispatch_jobs j JOIN orders o ON o.id=j.order_id WHERE j.status='FAILED'),
        'orders_with_retry',(SELECT count(DISTINCT j.order_id) FROM tomato.dispatch_jobs j JOIN orders o ON o.id=j.order_id
            WHERE j.attempts>1),
        'offer_attempts',(SELECT count(*) FROM offers),
        'expanded_radius_offers',(SELECT count(*) FROM offers WHERE search_radius_meters>:'normal_radius'::double precision),
        'beyond_normal_accepted',(SELECT count(*) FROM offers WHERE accepted_at IS NOT NULL
            AND reservation_distance_meters>:'normal_radius'::double precision),
        'search_radii_meters',(SELECT jsonb_agg(DISTINCT search_radius_meters) FROM offers),
        'max_reserved_distance_meters',(SELECT max(reservation_distance_meters) FROM offers),
        'offer_acceptances',(SELECT count(*) FROM offers WHERE accepted_at IS NOT NULL),
        'offer_expirations',(SELECT count(*) FROM offers WHERE status='EXPIRED'),
        'reassigned_after_expiry',(SELECT count(DISTINCT a.order_id) FROM offers a JOIN offers b
            ON a.order_id=b.order_id AND a.rider_id<>b.rider_id AND a.attempt<b.attempt
            WHERE a.status='EXPIRED' AND b.accepted_at IS NOT NULL),
        'offer_deadline_seconds',(SELECT jsonb_agg(DISTINCT extract(epoch FROM expires_at-offered_at)) FROM offers),
        'payment_events',(SELECT count(*) FROM payments),
        'applied_payment_events',(SELECT count(*) FROM payments WHERE outcome='APPLIED'),
        'riders_at_capacity',(SELECT count(*) FROM peaks p JOIN tomato.riders r ON r.actor_id=p.rider_id WHERE p.peak=r.capacity),
        'accepted_pairs',(SELECT count(*) FROM offers a JOIN offers b ON a.rider_id=b.rider_id AND a.id<b.id
            WHERE a.accepted_at IS NOT NULL AND b.accepted_at IS NOT NULL
              AND greatest(a.accepted_at,b.accepted_at)<least(a.released_at,b.released_at)),
        'peak_occupancy',(SELECT coalesce(max(peak),0) FROM peaks),
        'dispatch_latency_ms',(SELECT to_jsonb(dispatch_latency) FROM dispatch_latency),
        'invariants',to_jsonb(violations),
        'invariant_violations',invalid_search_radius+batch_overflow+incompatible_pairs+double_assignments+overlapping_slots+capacity_violations+duplicate_keys+
             duplicate_payments+terminal_unreleased+capacity_mismatch+outside_rider_scope
    ) AS report
    FROM violations
)
SELECT report::text AS report, (report->>'invariant_violations')::int>0
        OR (report->>'created')::int<>(report->>'expected_orders')::int
        OR (report->>'paid')::int<>(report->>'expected_orders')::int
        OR (report->>'delivered')::int<>(report->>'expected_orders')::int
        OR (report->>'assigned')::int<>(report->>'expected_orders')::int
        OR (report->>'failed_jobs')::int>0
        OR ((report->>'profile')='batch' AND (report->>'accepted_pairs')::int<>1)
        OR ((report->>'profile')='surge' AND (report->>'beyond_normal_accepted')::int<1)
        OR ((report->>'profile')='edge' AND ((report->>'reassigned_after_expiry')::int<1
                OR (report->>'riders_at_capacity')::int<1 OR (report->>'orders_with_retry')::int<1))
        AS failed
FROM result \gset
\echo :report
\if :failed
    -- Fail the command after emitting the report, without writing any data.
    SELECT 1/0;
\endif
ROLLBACK;
