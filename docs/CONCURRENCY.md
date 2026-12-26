# Transaction boundaries and contention

The order, payment and dispatch modules implement their transaction protocols on PostgreSQL. Outbox publication remains planned.

## Lock order

Use short READ COMMITTED transactions. Resolve candidate IDs using reads, then acquire the **subset needed** in this order. Re-read state after waiting. Sort multiple rows at each level by UUID, with slot number as a secondary key.

1. Actor identities and authorization state, when locking is required.
2. Orders.
3. Existing dispatch jobs.
4. Rider profiles, then capacity slots.
5. Offers, including the accepted row exposed as the assignment.
6. Append payment evidence, history and outbox rows in deterministic key order.

Lock identities FOR SHARE when checking concurrent disablement. Use FOR UPDATE for mutable business rows. Avoid lock upgrades. Acquire locks on existing parent rows before inserting children to account for foreign key locks. Do not acquire earlier locks after later ones. If a candidate changes, roll back and rediscover. A capacity edit takes only the rider then its slots. Location ingestion locks the enabled actor, rider profile (FOR KEY SHARE), then the current location row through a conditional UPSERT. It does not acquire an order lock or wait for dispatch while holding the location row.

Queue claims, reclaims and outbox leases each use **independent short transactions** that commit before any order work. A worker with a claim holds a token, not a database lock across transactions. An expiry scan should read candidate IDs first, then lock orders before offers. Never lock an offer and then request its order. No remote calls while holding row locks.

## Write protocols

1. **Create order.** Validate ownership. Fingerprint a versioned canonical request with stable field ordering, decimal normalization and coordinate conventions. Insert with `ON CONFLICT ON CONSTRAINT order_customer_key DO NOTHING RETURNING id,total`. The winner appends initial PLACED history and an outbox event atomically. A loser reads the committed row in a **new statement** under READ COMMITTED, compares the digest, returns the original creation projection on a match and rejects changed input. Never substitute today's mutable status. If the winner rolls back, the waiting insert can proceed.
2. **Payment.** Authenticate signature, timestamp and unchanged body before parsing. Capture a raw-body digest. Check for an existing event ID, then lock the order and recheck the event before comparing amount and cancellation state. Same ID and digest is a retry. A changed digest is a conflict. Insert a final outcome with ON CONFLICT on the provider ID, and reload the winner on a cross-order ID race. APPLIED and its independent PAYMENT version 1 outbox envelope commit atomically. Further matching events for a paid order may be IGNORED. Acceptance checks the committed APPLIED row under the order lock.
3. **READY.** Under the order lock, verify the state edge, update status, use the returned version for history and the event, and insert one queued dispatch job in the same transaction. Commit before asynchronous dispatch begins.
4. **Claim and recover.** Execute [claim](../src/test/resources/sql/claim.sql) or [reclaim](../src/test/resources/sql/reclaim.sql) alone and commit. Both skip locked rows, increment attempts and issue a fresh UUID. The business transaction first discovers one eligible candidate, preferring untried riders, and locks its enabled actor FOR SHARE SKIP LOCKED. Then lock order and job and verify token, state and wall-clock deadline. Use [completion](../src/test/resources/sql/complete.sql) as the final guarded write. An empty result requires rollback, including any newly inserted offer. A random token fences database writes by equality only. External side effects need idempotency.
5. **Reserve capacity.** Check existing allocation and applied payment. Lock only the selected available rider FOR UPDATE. This conflicts with the location writer's FOR KEY SHARE. Lock a free slot using SKIP LOCKED, then recheck freshness and distance. If eligibility or capacity changed, roll back and rediscover on the next attempt. Never take another rider lock in distance order.
6. **Create offer.** Recheck READY, no existing winner and current lease. Insert one PENDING row with the selected slot. Reuse a single database timestamp for both bounds when supplying a custom timeout. Record the attempt and outbox event. Complete the job with the same token and commit. On a slot conflict, roll back before selecting another candidate.
7. **Accept.** Resolve IDs, lock in global order and verify authenticated rider, matching order and slot, PENDING status, READY order and continued eligibility. After obtaining the locks, sample **clock_timestamp()** once. The interval is half-open. A delayed request loses even if it started before expiry. Update the same row to ACCEPTED with that instant. Commit with history or event writes as applicable. An identical retry can read the existing assignment.
8. **Expire.** Scan the offers_due index in deadline and UUID order without locking offers. In a separate transaction per result, lock the order, any active job, rider profile, slot, then the original PENDING offer. Skip busy orders, riders, slots and offers. Sample clock_timestamp() after locking. At or after the deadline set status and release_reason to EXPIRED and released_at to that instant. This frees the slot. For READY orders preserve any queued or leased job, otherwise insert one using the active-job unique index. Append OfferExpired at OFFER version 2, mutually exclusive with OfferAccepted. Any failure rolls the transaction back.
9. **Cancel.** Lock the order, job and any current allocation in order. Check caller and cancellation policy. Cancel queued or leased work and clear lease fields. Release pending offers as CANCELLED. Preserve an accepted offer's ACCEPTED status and set its release reason to CANCELLED. Only then mark the order CANCELLED with metadata, history and event.
10. **Pickup and delivery.** Verify the assigned rider and legal transition. Set picked_up_at on the assignment and move the order to PICKED_UP atomically. On delivery set release reason DELIVERED and released_at before updating the order to DELIVERED. Append history and outbox records in the same transaction.
11. **Release and resize.** Committed release removes the live slot key. No second decrement exists. Released rows cannot be reactivated. Update the rider capacity under the rider lock. Shrink fails if a removed slot is occupied, even if another lower slot is vacant. Defer shrinking until those specific slots are free.
12. **Publish.** Insert events in the originating transaction. A future publisher leases pending rows using the claim pattern and commits. Publish outside locks, then acknowledge only the current, unexpired token. Recover expired leases. A crash after sending can produce duplicate delivery. Deduplicate by event ID and reconcile aggregate versions before applying side effects.

### Deadline example

Run this statement **after** locking the order, rider, slot and offer. Bind the authenticated IDs. Zero rows cannot signify new acceptance.

```sql
WITH instant AS MATERIALIZED (SELECT clock_timestamp() AS t)
UPDATE tomato.delivery_offers o
SET status = 'ACCEPTED', accepted_at = instant.t
FROM instant
WHERE o.id = :offer AND o.rider_id = :rider AND o.order_id = :order
  AND o.status = 'PENDING' AND instant.t >= o.offered_at AND instant.t < o.expires_at
RETURNING o.id;
```

Stored timestamp checks cannot detect a deliberately backdated value. Transaction start time and statement start time can both predate a lock wait.

## Retry and failure policy

[OfferExpirationWorker](../src/main/java/com/tomato/live/dispatch/OfferExpirationWorker.java) advances past a full batch, then wraps after reaching the end. Locked or failed rows remain discoverable. The scan cursor is disposable. Shutdown stops new iterations and allows the current transaction to finish.

[DispatchQueue](../src/main/java/com/tomato/live/dispatch/DispatchQueue.java) alternates first choice between due and expired work, falling back to the other index when empty. Each claim increments attempts. The processor runs only for READY orders with a valid lease. A final guarded update commits with its writes. Unavailability and exceptions roll back processor writes before a separate transaction locks the job and rechecks token and deadline. Shutdown stops submissions and allows 25 seconds to drain before interruption.

- No suitable rider is a scheduling outcome. Return the job to QUEUED with a later available_at, clear lease fields, keep failures unchanged and allow earlier wake-up on new availability. Do not spin or exhaust the error budget.
- For processing failures, increment failures, clear the lease and choose bounded exponential backoff with jitter. At max_failures mark FAILED for operational review. Keep last_error to a short sanitized code or summary. Rescheduling and failure updates require the same fencing as completion.
- On serialization failure (40001) or deadlock (40P01), roll back the entire command and retry a bounded number of times with jitter. Treat a lock timeout (55P03) as contention and reconsider the candidate. Interpret unique violations (23505) by constraint name. A duplicate payment or order may be a replay, while an occupied slot needs reselection. Do not retry malformed input or unrelated failures as conflicts.
- Global ordering reduces deadlocks but cannot eliminate every conflict from implicit foreign key or index locks. A lost commit response requires lookup by durable identity before retrying.

## Evidence and limits

[DatabaseConcurrencyTest](../src/test/java/com/tomato/live/database/DatabaseConcurrencyTest.java) starts two transactions with distinct backend PIDs and bounded barriers. Winners contend on the real indexes. Job claimers must both return before either commits. [DatabaseIntegrityTest](../src/test/java/com/tomato/live/database/DatabaseIntegrityTest.java) covers stale tokens, release, history and transactional rollback. [OfferIntegrationTest](../src/test/java/com/tomato/live/dispatch/OfferIntegrationTest.java) exercises worker contention, cancellation, acceptance and deadlines across lock waits. [OfferExpirationIntegrationTest](../src/test/java/com/tomato/live/dispatch/OfferExpirationIntegrationTest.java) covers competing expiration transactions, restart, rollback, acceptance, cancellation and reassignment.
