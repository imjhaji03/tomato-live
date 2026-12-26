# Tomato Live database

PostgreSQL 17 and PostGIS 3.6. All application relations live in `tomato`. PostGIS functions and types live in `public`. The diagram shows live slot references. Historical offers retain the slot number. Assignments are a view. The outbox association is logical because multiple aggregate types may produce events.

```mermaid
erDiagram
    ACTORS ||--o| RESTAURANTS : profiles
    ACTORS ||--o| RIDERS : profiles
    ACTORS ||--o{ ORDERS : owns
    RESTAURANTS ||--o{ ORDERS : prepares
    RIDERS ||--o| RIDER_LOCATIONS : reports
    RIDERS ||--|{ RIDER_SLOTS : owns
    RIDERS ||--o{ DELIVERY_OFFERS : receives
    RIDER_SLOTS |o--o| DELIVERY_OFFERS : reserves
    ORDERS ||--o{ DELIVERY_OFFERS : attempts
    DELIVERY_OFFERS ||--o| DELIVERY_ASSIGNMENTS : projects
    ORDERS ||--o{ PAYMENT_EVENTS : receives
    ORDERS ||--o{ ORDER_HISTORY : records
    ACTORS |o--o{ ORDER_HISTORY : changes
    ORDERS ||--o{ DELAY_CLASSIFICATIONS : explains
    ORDERS ||--o{ DISPATCH_JOBS : schedules
    ORDERS |o..o{ OUTBOX : "logical example"
```

## Migration map

| Version | Relation | Responsibility and integrity |
| --- | --- | --- |
| V1 | Extension baseline | Existing PostGIS check. Flyway maintains its own `flyway_schema_history`. |
| V2 | actors | Stable UUID subject, one role, enabled and evaluation flags, creation time. CUSTOMER and ADMIN need no additional profile. |
| V2 | restaurants | Actor PK, typed role FK, current pickup point. |
| V2 | riders | Actor PK, typed role FK, positive smallint capacity, separate operational availability. |
| V3 | rider_locations | One current geography point per rider, server receipt and optional device time. |
| V3 | rider_slots | Numbered capacity units. Primary key (rider_id, slot_no). |
| V4 | orders | Customer and restaurant FKs, pickup and destination snapshots, exact total, status, scoped creation key and hash, version, promise and cancellation fields. |
| V4 | order_history | Append-only transition records keyed by order and version, optional responsible actor, reason and correlation ID. |
| V4 | delay_classifications | Timestamped reason codes for operations and grounded support. No chat transcript. |
| V5 | payment_events | Append-only final provider outcomes. APPLIED is the authoritative payment effect. |
| V6 | delivery_offers | Attempts, pending reservations, acceptance, pickup, release and preserved outcomes. |
| V6 | delivery_assignments | View of accepted offers, including released assignments. Filter released_at IS NULL for current assignments. |
| V7 | dispatch_jobs | Scheduled work, worker lease, attempt and failure counters, terminal state and sanitized error. |
| V7 | outbox | Versioned event envelopes with JSONB payload, delivery status, retries, lease and publication time. |
| V8 | delivery_offers | Immutable effective search radius and reservation distance. Both nullable for pre-V8 records. |

Flyway runs automatically at startup. The local bootstrap installs PostGIS and creates the non-superuser schema owner. Deploy new versioned files only. Never edit a migration applied to a shared database. A new test database runs through V8 in a single startup. Upgrade tests first migrate only V1, apply V2–V8, validate checksums and verify a second migration is a no-op. No business rows are seeded. Ordinary entity deletion is restricted by references. Only dependent slot and latest-location records cascade on rider removal. Disable actors to retain identity.

## Representation and invariants

**Identity.** The actor UUID is the JWT subject. Keep signing keys and tokens outside the database. Synthesized role columns participate in composite foreign keys to enforce matching profiles and CUSTOMER ownership. A RIDER identity may exist before its profile is created. Insert both transactionally. Disabled actors keep historical links.

**Money.** The contract does not identify major or minor units. The `tomato.amount` numeric domain preserves input magnitude, requires a finite positive value below 10¹⁸ and permits up to six nonzero fractional places. This is a local precision policy. Extra trailing zeros are harmless. Reject excess precision rather than rounding it silently. Bind and serialize Java BigDecimal directly as a JSON number. Compare numerically. For example, 500 remains 500 and 500.25 remains 500.25. No implicit factor of 100. Clarify currency before supporting multiple units.

**Orders.** Copy the restaurant's position into pickup at creation so later moves do not rewrite routing inputs. Destination is the delivery snapshot. A server-generated UUID, scoped key (1–256 bytes), 32-byte request fingerprint, total and creation time survive updates. The replayable creation response is id, original PLACED status and immutable total. If the future API adds mutable response fields, persist their original values before promising exact replay. No temporary key rows or cleanup cycle. The order trigger increments version and refreshes updated_at. A version is a revision, not necessarily a status transition. Include the version in history and use the order lock or a version predicate for conditional writes. Store cancellation time and reason for cancelled orders only. Full transition policy and matching history inserts belong to the service.

**Payments.** Use one provider event namespace. The event ID primary key handles redelivery. Compare the stored 32-byte raw-body digest before treating a retry as identical. A generated applied_total participates in a composite FK to the order only for APPLIED events. Mismatched amounts can be recorded as REJECTED. The partial unique index prevents a second success even with another provider ID. Keep only authenticated, structurally valid events with known orders. Signing material, raw bodies and credentials stay out of this ledger. Audit rows reject UPDATE and DELETE. The schema owner remains privileged, so these are ordinary DML protections, not tamper-proof archives.

**Spatial data.** Use `tomato.geo_point(longitude, latitude)` before converting input to geography(Point,4326). The helper checks longitude in [-180,180] and latitude in [-90,90] before PostGIS normalization. The location API validates both coordinates first. The latest-location UPSERT accepts greater device instants and all untimestamped pings, holding the greatest device timestamp in device_at even when an untimestamped ping replaces the point. Ignored pings preserve received_at. Untimestamped pings use database acceptance order. The API bounds future clock skew to 60 seconds. After a device clock reset, untimestamped pings continue updating until device instants advance past the watermark. Only server receipt determines freshness. Exactly 60 seconds old is offline by default.

**Time.** TIMESTAMPTZ stores instants. UTC sessions and the Java runtime provide consistent display. Defaults use database time. The offer's default 30-second window uses the same statement timestamp for both bounds. Pass both bounds together to change it. Use actual wall-clock time after locks for deadline decisions. Scheduled retry and lease fields are absolute instants. Refresh job updated_at on every mutation.

**Capacity.** A trigger provisions one slot for each number from 1 to capacity. The capacity copy in each slot references the rider's current pair (actor_id, capacity) with cascading updates. A local range check rejects invented slot numbers. Shrinking deletes high slots before the parent change. A foreign key prevents deleting a live slot. The operation rolls back if any affected slot is held. Released offers use a generated NULL active_slot, allowing retirement without losing historical numbers. Treat slot provisioning as database-owned and change capacity through riders only. Deleting a free slot manually would reduce available supply.

**Allocation.** Every offer starts PENDING. Its ID, order, rider, slot, attempt and deadline cannot be rewritten. ACCEPTED retains that row and slot. A single filtered unique index covers pending and accepted orders, even after an accepted assignment is released. Another covers all unreleased rider slots. This allows multiple different orders per rider up to capacity. A released attempt is immutable. Acceptance must be inside the stored half-open window. A live offer requires an order in READY or PICKED_UP, so closing the order requires releasing it first. The worker reserves slots only for paid READY orders. Expired or cancelled unaccepted offers remain historical. An accepted cancellation uses release_reason, keeping the accepted milestone. No independent assignment write can introduce mismatched identities.

## Indexes and representative SQL

| Access | Index and rationale |
| --- | --- |
| Actor role, rider capacity, order total and open state | Composite unique keys are required targets for the typed and conditional FKs. |
| Order lists and creation retries | customer_orders and restaurant_orders support descending creation order with UUID ties. orders_by_status filters by status and modification time. order_customer_key handles replay. |
| Position and availability | Latest rider PK supports UPSERT. rider_position_gist narrows radius candidates. rider_freshness supports receipt ranges without a moving index predicate. rider_slots PK enumerates slots. |
| Allocation | one_occupant_per_slot covers reservations and assignments with a rider prefix. one_offer_or_assignment guards the order. rider_pending serves rider inboxes. offers_due supports expiry scans. order_attempts and delays_by_order serve historical queries. |
| Payment and history | Provider PK deduplicates. one_payment_per_order selects the successful effect. payment_audit lists receipts. The history PK orders transitions by version. |
| Jobs and publishing | one_dispatch_per_order limits live work. jobs_due, jobs_abandoned, outbox_due and outbox_abandoned support ordered, state-specific scans. The outbox aggregate key supports replay by revision. |

The following JDBC files are executed by the test suite. Parameters are in positional order.

- [Insert or update location](../src/test/resources/sql/location.sql) takes rider, longitude, latitude and optional device time. A discarded sample returns zero rows.
- [Nearest eligible riders](../src/test/resources/sql/nearest.sql) takes longitude, latitude and radius in meters. ST_DWithin filters, ST_Distance calculates spheroidal meters, and UUID breaks ties. Recheck availability under locks.
- [Claim](../src/test/resources/sql/claim.sql) and [reclaim](../src/test/resources/sql/reclaim.sql) take a worker ID. [Complete](../src/test/resources/sql/complete.sql) takes a job ID and lease token. DispatchQueue adapts these statements for configurable leases and transactional processing.

To select an available slot after locking the rider, run the following inside the reservation transaction. The unique live-slot index remains the final arbiter.

```sql
SELECT s.slot_no FROM tomato.rider_slots s
WHERE s.rider_id = :rider AND NOT EXISTS (
    SELECT FROM tomato.delivery_offers o
    WHERE o.rider_id = s.rider_id AND o.slot_no = s.slot_no AND o.released_at IS NULL
)
ORDER BY s.slot_no LIMIT 1 FOR UPDATE OF s SKIP LOCKED;
```

## Observed plans

[DatabaseQueryPlanTest](../src/test/java/com/tomato/live/database/DatabaseQueryPlanTest.java) loads 5,000 riders on a coordinate grid, 10,000 slots, 5,000 orders, 2,500 pending offers, 2,500 jobs and 5,000 outbox events (100 pending). It collects statistics and runs EXPLAIN (ANALYZE, BUFFERS) using the default planner on disposable PostgreSQL 17.11 / PostGIS 3.6.4 under Docker Desktop. The claim is rolled back. No planner switches or plan-shape assertions.

The observed 250 m search used a GiST bitmap scan with 25 candidates and 21 spatial matches before the limit. Slot availability used index-only scans on the slot PK and one_occupant_per_slot. An earlier empty-offers fixture produced a sequential scan on that empty relation. Customer retry lookup used order_customer_key. Claim, upcoming expiry and pending publication used jobs_due, offers_due and outbox_due. These single-run observations describe access paths, not throughput or latency guarantees.

## Replay and retention

The outbox allows one envelope per aggregate type, UUID and positive version. Allocate revisions under the aggregate lock. If several notifications share a revision, use a single envelope or a separate explicit event ordinal in a future migration. Consumers should deduplicate by event UUID, enforce per-aggregate order where needed and recover gaps from authoritative state. UUIDs, timestamps and sequence allocation do not establish global commit order. Concurrent publishers can deliver out of order. Tracking reconnects reauthorize and read the current order and latest-position snapshot directly. Location pings overwrite the current point.

Keep idempotency keys for the supported order retry lifetime. Preserve financial and operational evidence according to a defined retention policy before introducing archival jobs. Bound published-event and completed-job retention only after the replay window is agreed. Never purge pending work, active leases or undelivered events as ordinary history. Keep errors and payloads minimal and sanitized.

See [CONCURRENCY.md](CONCURRENCY.md) for lock order, business transactions and failure recovery.
