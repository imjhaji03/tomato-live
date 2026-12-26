-- Job id, token. Zero rows requires rollback of ALL associated business writes.
WITH locked AS MATERIALIZED (
    SELECT id FROM tomato.dispatch_jobs WHERE id = ? FOR UPDATE
)
UPDATE tomato.dispatch_jobs j
SET status = 'DONE', worker_id = NULL, lease_token = NULL, lease_until = NULL, updated_at = clock_timestamp()
FROM locked WHERE j.id = locked.id AND j.status = 'LEASED'
    AND j.lease_token = ? AND j.lease_until > clock_timestamp()
RETURNING j.id
