# Tomato Live architecture

A Spring Boot modular monolith serves the HTTP API, Swagger UI and scheduled workers. PostgreSQL/PostGIS coordinates concurrent writers. In the [production configuration](DEPLOYMENT.md), nginx terminates HTTPS, forwards the same origin and streams SSE without buffering. Only nginx publishes a port. The application has outbound access for Workers AI. The database uses an internal network and a persistent volume.

```mermaid
flowchart TD
    Clients[API clients, simulator and payment provider] --> Proxy[nginx TLS]
    Proxy --> Web
    subgraph JVM[Spring Boot]
        Web[Swagger and Spring Security] --> API[Role and ownership checks, rate limits]
        API --> Writes[Evaluation, orders, payments, rider locations and offers]
        API --> Support[Customer support]
        API --> Tracking[SSE refresh and bounded writers]
        Support --> Facts[Tracking, route and ETA queries]
        Tracking --> Facts
        Workers[Scheduled dispatch and expiry workers] --> Planner[Spatial ranking, batching and surge]
    end
    Support -->|Tool selection| AI[Workers AI]
    Writes --> DB[(PostgreSQL and PostGIS)]
    Support --> DB
    Facts --> DB
    Workers -->|Claim jobs and release expired offers| DB
    Planner -->|Reserve and complete| DB
```

## Data model and lifecycle

- `actors` identifies customers, restaurants, riders and administrators. `restaurants` and `riders` extend those identities. Each rider has at most one `rider_locations` row and explicit `rider_slots` for capacity.
- `orders` stores customer, restaurant, endpoints, exact total, status and customer-scoped creation key. `order_history`, `payment_events` and `delay_classifications` retain transitions, payment evidence and observed waiting conditions.
- `dispatch_jobs` stores durable work. `delivery_offers` links an order to a rider slot through reservation, acceptance and release. The `delivery_assignments` view derives assignments from accepted offers. `outbox` stores transactional events. See the [schema, indexes and query plans](docs/DATABASE.md).
- PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED. The restaurant accepts after payment and marks ready. The assigned rider picks up and delivers. Customer, participating restaurant or administrator can cancel through READY. CANCELLED and DELIVERED are terminal.

## Request and transaction boundaries

- `configuration` defines access and required production settings. `shared` handles request IDs and sanitized errors. The correlation filter accepts up to 64 ASCII letters, digits, dots, underscores or hyphens. Otherwise it generates a UUID. It returns the ID in `X-Correlation-ID` and includes it in the logging context for the request.
- The JVM and JDBC sessions use UTC. The Flyway history table lives in `tomato`. V1 enables and queries PostGIS in `public`. The local image installs spatial extensions first and a bootstrap script creates the restricted schema owner.
- Health checks the database through the connection pool. Public health has only a status. The local profile additionally allows token-protected metrics via a separate security chain.
- [Spring Security resource server](https://docs.spring.io/spring-security/reference/7.0/servlet/oauth2/resource-server/jwt.html) uses Nimbus with pinned HS256, required expiration, issuer `https://tomato-live.local` and audience `tomato-live-api`. JWT subject is the actor UUID. Each request checks the enabled record and role. Controllers can inject `@AuthenticationPrincipal AuthenticatedActor`. The order module checks persisted ownership or active assignment. Status writes repeat the authorization check after locking.
- Evaluation permits anonymous creation only when explicitly enabled. A single JDBC transaction batches actors, typed profiles and fresh rider locations. PostGIS projects nearby positions and existing triggers provision slots. Token issuance precedes commit. A separate offline command issues ADMIN tokens for provisioned administrators. No passwords or JWTs are stored in the database.
- The order API implements the fulfillment state machine including cancellation, exact amounts and customer-scoped idempotency. Creation inserts the order, history and outbox in one transaction. Replay uses a canonical fingerprint and reconstructs the original PLACED response. State changes serialize on the order row, verify actor and ownership, require payment for ACCEPTED, enqueue READY and release allocation capacity on cancellation or delivery.
- The signed payment webhook verifies the exact raw bytes and a 300-second timestamp window before JSON parsing. A locked order and global provider event key serialize competing payment effects. Valid rejected and ignored outcomes are retained in the append-only ledger. The APPLIED row and PAYMENT outbox event keyed by order UUID at version 1 commit together. Order status and order event revisions remain independent of the payment aggregate.
- The rider location API checks enabled rider ownership and profile, then atomically UPSERTs one geography point. Timestamped updates must advance the device-time watermark. Untimestamped updates preserve that watermark while refreshing the point and database receipt time. NearestRiders uses ST_DWithin with the GiST index, spheroidal ST_Distance in meters, receipt age, availability, actor enablement and free-slot filtering. UUID breaks distance ties. A caller can exclude attempted riders and limit results.

## Dispatch and recovery

A bounded worker claims due or abandoned jobs using `FOR UPDATE SKIP LOCKED`. Each claim commits a fresh lease token. A stale token or elapsed lease aborts completion and rolls back the reservation. No rider means a two-second retry without a failure. System failures use bounded exponential backoff up to 60 seconds and eventually mark work FAILED. Partial unique indexes permit one active job per order and one occupant per slot. A single order index covers both PENDING and ACCEPTED offers. Accepted rows retain that status after release, preventing a second assignment.

- Dispatch uses a fixed-delay Spring scheduler with bounded direct handoff. Every claim commits independently. In a new transaction the planner selects one eligible rider and locks that actor. The queue then locks the READY order and leased job. The processor checks payment and allocation, locks one rider profile and free slot, then checks location again. A lost race reschedules discovery. The PENDING offer, OFFER version 1 event and guarded completion commit together.
- Optional batching filters candidates and repeats the same PostGIS predicate under the rider and slot locks. The rider profile serializes reservation, pickup and release, so a plain read of the other order avoids a second order lock. The check caps simultaneous occupancy at two and bounds detour over either solo trip. Following either solo path with a round trip to each nearby counterpart adds at most twice the pickup and delivery gaps combined. A shortest legal sequence cannot cost more.
- Optional surge dispatch samples local READY demand and free eligible slots in the normal search radius. At a configurable minimum count and pressure threshold, the attempt searches the configured expanded radius. The snapshot adds no locks. The chosen radius follows the candidate into reservation, where the existing profile and slot locks protect eligibility and distance rechecks. V8 persists the radius and actual reservation distance in the offer transaction, so acceptance continues to use that radius after changes in demand or configuration. Queue order and fencing remain independent of pressure.
- The rider route and tracking share a PostGIS distance matrix from the same query as the active assignments. The planner tries six pickup-before-delivery permutations, skips completed pickups and breaks ties in canonical order UUID order. Rider responses contain remaining stops. Customer ETA uses only the cumulative distance through that order's delivery. No persistent batch state is needed.
- Acceptance locks the rider identity, order, profile, slot and offer. PostgreSQL samples wall time after lock waits. New acceptance at or beyond the 30-second deadline returns 409. The ACCEPTED update and OFFER version 2 event commit together. Retries return the active assignment without another event. The assignment view supplies order details and rider authorization. Pickup preserves occupancy until delivery. See [concurrency protocols](docs/CONCURRENCY.md).

- The expiration worker reads a bounded page of due PENDING offers from PostgreSQL. Each release runs in a separate transaction under the parent order lock. The released offer, OfferExpired event and any replacement job commit together. Existing leases stay intact. A restart scans persisted deadlines from the beginning.
- Candidate ranking groups attempts by rider for this order. An eligible untried rider takes precedence over a closer retry. After the cooldown, expired riders compete by distance and UUID. A new reservation always uses a fresh offer row.

## Tracking, support and operational checks

- Tracking reads order, enabled customer, active accepted assignment and current location in a single PostgreSQL statement. Only READY or PICKED_UP orders expose an accepted rider. PostGIS calculates remaining distance and the reusable ETA service applies configured speed and road adjustment. Stale or missing locations make ETA unavailable. Delivery clears tracking location and reports zero ETA.
- Spring MVC SSE streams send complete snapshots. One scheduled batch reads distinct order IDs once per refresh, validates customer identity and compares snapshots, including freshness changes. Each admitted stream has one bounded latest-update mailbox and a virtual-thread writer. Slow response writes are isolated from database refresh, dispatch and location ingestion. The stream closes on authorization loss, expiration, terminal status or timeout. Reconnection takes a fresh snapshot from PostgreSQL.

- Customer support verifies ownership before a bounded Workers AI Chat Completions call. The model can select `get_order_status`, `get_delay_reason` or both using privacy-minimized question words. The server validates names and empty arguments, then executes the requested functions with the customer and order bound internally. A short transaction rechecks the enabled customer and locks the order before reading ETA, payment, dispatch and offer evidence. The same transaction appends a classification only if the reason changed. The response renderer uses these verified facts. Invalid or unavailable provider calls use the same deterministic facts without claiming tool execution. No database transaction spans provider I/O.

- The Dockerized asynchronous simulator drives the public APIs with bounded concurrency, moving rider locations, signed payments and sampled tracking streams. An independent read-only PostgreSQL verifier scopes queries to the generated actor and order-key manifest and checks historical half-open offer occupancy intervals, peak capacity, uniqueness and terminal releases. Arrival and drain times are measured separately.

- The API security chain applies optional token buckets after route authorization and before controller work. Separate bounded tables use actor UUIDs or the immediate socket peer, with a monotonic refill clock and synchronized updates per category. Buckets can be reclaimed only after a fully refilled idle interval. Spring MVC async and error dispatches skip charging. Rate-limit rejections increment one of eight category counters in the existing protected Prometheus registry. State is local to each running instance.

## Scaling and trade-offs

Location writes update one indexed point per rider without retaining ping history or emitting an event per ping. Server receipt time excludes a silent rider at 60 seconds. Dispatch queries filter by spatial radius before sorting distances. Keep combined JDBC pool sizes within database capacity and monitor WAL, index churn, queue age and lock waits as write traffic grows.

A single database makes order, job and slot changes atomic, but also concentrates load and recovery risk. Competing workers share database leases. Each JVM owns its own SSE subscribers and quotas. Refreshing committed snapshots simplifies reconnection and can coalesce rapid updates. Outbox events remain in PostgreSQL without an external publisher. The dispatch workers consume durable jobs directly. Container restarts preserve database state. Host or disk loss requires a tested backup.
