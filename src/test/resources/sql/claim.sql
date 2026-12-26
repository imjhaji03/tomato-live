-- worker id. Use one short transaction and commit before processing.
WITH candidate AS (
    SELECT id FROM tomato.dispatch_jobs
    WHERE status = 'QUEUED' AND available_at <= statement_timestamp()
    ORDER BY available_at, id
    LIMIT 1 FOR UPDATE SKIP LOCKED
)
UPDATE tomato.dispatch_jobs j
SET status = 'LEASED', attempts = attempts + 1, worker_id = ?, lease_token = gen_random_uuid(),
    lease_until = clock_timestamp() + interval '30 seconds', updated_at = clock_timestamp()
FROM candidate c WHERE j.id = c.id
RETURNING j.id, j.order_id, j.lease_token
