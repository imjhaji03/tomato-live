-- New worker id. A fresh token fences the former lease holder.
WITH abandoned AS (
    SELECT id FROM tomato.dispatch_jobs
    WHERE status = 'LEASED' AND lease_until <= statement_timestamp()
    ORDER BY lease_until, id
    LIMIT 1 FOR UPDATE SKIP LOCKED
)
UPDATE tomato.dispatch_jobs j
SET attempts = attempts + 1, worker_id = ?, lease_token = gen_random_uuid(),
    lease_until = clock_timestamp() + interval '30 seconds', updated_at = clock_timestamp()
FROM abandoned a WHERE j.id = a.id
RETURNING j.id, j.order_id, j.lease_token
