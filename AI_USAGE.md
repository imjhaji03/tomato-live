# AI Assistance Record

This record documents the AI assistance used in developing, testing, and documenting the submitted Tomato Live backend. It covers the functionality and engineering artifacts included in the final submission.

## 2026-12-25 · Final backend acceptance

OpenAI Codex audited the required API contracts against the hackathon brief, verified Swagger documentation in an incognito browser, and exercised the HTTPS order lifecycle, organizer-signed payments, SSE tracking, and both live Workers AI tools.

The acceptance environment used externally configured credentials provided by the developer.

All 164 automated tests passed. The evaluation workload delivered 300 orders across 100 riders with zero unexpected HTTP errors and zero database invariant violations.

## 2026-12-25 · Payment and AI integration verification

The developer configured and confirmed the organizer-provided webhook secret externally.

Codex verified the isolated HTTPS stack, rejection of invalid payment signatures, payment replay across an application restart, persistent dispatch, and the complete delivery lifecycle.

The live Workers AI model selected both expected tools in response to the required support questions. Read-only database verification confirmed the persisted delay classification.

## 2026-12-24 · Production configuration and acceptance testing

Codex audited API contracts and security boundaries, prepared the production Docker Compose and nginx configuration, corrected OpenAPI responses and the payment helper, and updated the operating guides.

Verification included 164 Maven tests, Swagger documentation checks, the 300-order HTTPS workload, read-only database checks, and application restart recovery.

After external credential configuration, genuine Workers AI requests selected `get_order_status` and `get_delay_reason` against an authorized customer order.

Earlier fallback and mocked provider tests remain separate verification evidence.

## 2026-12-24 · Payment testing utility

Codex implemented a local signed-payment helper to support reproducible testing of the HMAC-authenticated payment webhook without exposing signing credentials to API consumers.

## 2026-12-24 · Rate limiting

Codex implemented configurable per-actor and socket-peer token buckets, protected rejection metrics, automated tests, and a simulator recovery probe.

The focused probe verified an expected HTTP 429 response followed by successful request processing after token refill.

The 300-order evaluation workload with batching, surge, and rate limiting enabled delivered all orders with zero unexpected HTTP 429 responses and zero database invariant violations.

All 164 Maven tests and Compose configuration validation passed.

## 2026-12-23 · Surge-aware dispatch

Codex implemented database-derived demand pressure, bounded search-radius expansion, immutable radius and distance metadata, acceptance checks, integration tests, and focused simulator verification.

Full Maven verification passed 157 tests.

A focused six-order workload accepted two offers beyond the normal dispatch radius and delivered all orders with zero invariant violations.

The evaluation workload delivered 300 orders across 100 riders, with all five sampled SSE streams passing and zero database invariant violations.

## 2026-12-23 · Route-compatible batching

Codex implemented optional route compatibility checks, transactional revalidation, shared route and ETA planning, the rider route endpoint, integration tests, and simulator verification.

The focused scenario delivered two compatible orders using one rider.

The 300-order evaluation workload recorded 65 overlapping accepted pairs and zero database invariant violations.

All 149 automated tests passed.

## 2026-12-23 · Traffic simulation and invariant verification

Codex implemented the asynchronous simulator, Docker-based execution, read-only historical database invariant checks, and isolated test runner.

Verification covered:

- A six-order smoke workload.
- The 300-order, 100-rider, 120-second arrival workload.
- A four-order expiration and capacity scenario.
- Automated health checks.

All orders were delivered with zero measured database invariant violations. The full Maven suite passed 141 tests, and k6 passed 40 of 40 health checks.

These results represent controlled local measurements with accelerated simulated rider movement.

## 2026-12-23 · Grounded AI customer support

Codex implemented ownership-scoped Workers AI tool selection, server-rendered answers, deterministic fallback, and evidence-based operational delay classification.

Eight HTTP-provider and PostgreSQL integration tests passed within the full 141-test suite.

Initial verification used a mock provider. Genuine Cloudflare inference was subsequently verified after external credentials became available.

## 2026-12-23 · Realtime tracking and ETA

Codex implemented customer-authorized SSE snapshots, batched PostgreSQL refresh, bounded subscriber delivery, and PostGIS-based ETA calculation.

Six HTTP streaming integration tests covered assignment, location updates, authorization, reconnect behavior, and terminal stream closure.

The full Maven suite passed 133 tests. Compose validation and packaged SSE verification passed.

## 2026-12-23 · Offer expiration and reassignment

Codex implemented automatic offer expiration, transactional capacity release, dispatch requeueing, cooldown-based rider retries, and 11 PostgreSQL integration tests.

Verification included application restart across a pending offer deadline, rejection of late acceptance, and assignment to another eligible rider.

All 127 Maven tests passed.

## 2026-12-23 · Atomic rider reservation and acceptance

Codex implemented asynchronous rider reservation, the rider offer inbox, offer acceptance, assignment details, and 14 PostgreSQL integration tests.

Verification exercised concurrent reservation, capacity enforcement, acceptance retries, and transactional rollback.

All 116 automated tests and the packaged payment-to-assignment smoke test passed.

## 2026-12-23 · Durable asynchronous dispatch queue

Codex implemented PostgreSQL lease recovery, transactional job completion, retry policies, bounded Spring workers, and ten integration tests.

All 102 Maven tests and Compose configuration validation passed.

## 2026-12-23 · Rider location ingestion

Codex implemented authenticated latest-location UPSERTs, device timestamp ordering, location freshness checks, and nearest eligible rider queries using PostgreSQL/PostGIS.

Nine integration tests were added.

Full Maven verification passed 92 tests. A packaged 100-rider smoke test processed 200 location updates while retaining exactly 100 current location rows.

## 2026-12-23 · Signed payment processing

Codex implemented raw-body HMAC signature verification, strict payload validation, append-only idempotent payment processing, transactional event recording, documentation, and automated tests.

Verification covered forged signatures, replay handling, duplicate payment prevention, and startup rejection without a required payment secret.

All 83 Maven tests passed.

## 2026-12-23 · Order management and idempotency

Codex implemented order creation, retrieval, transactional lifecycle transitions, request canonicalization, and idempotent order creation using existing database constraints and authentication.

Ten PostgreSQL HTTP integration tests and a state-machine test were added.

All 67 Maven tests, Compose validation, and packaged order API verification passed.

## 2026-12-22 · Authentication and authorization

Codex implemented database-backed JWT authentication, role and ownership checks, an offline operator command, transactional evaluation actor generation, test coverage, and documentation.

Verification included a disposable Docker environment, operator command execution, a 410-actor evaluation payload, protected metrics, and API documentation.

All 56 Maven tests passed.

## 2026-12-22 · Database architecture

OpenAI Codex assisted with the design and implementation of Flyway V2–V7, database constraints, concurrency references, representative SQL, and PostgreSQL integration tests.

Design decisions included exact monetary amounts, customer-scoped idempotency keys, an append-only payment ledger, typed actor references, shared rider capacity reservations, and lease-token verification.

Verification included simultaneous database sessions, restricted-role upgrades, query execution plans, and Docker-based database testing.

Both local verification environments passed 40 tests.

See [database query plans](docs/DATABASE.md#observed-plans) and [concurrency evidence](docs/CONCURRENCY.md#evidence-and-limits).

## 2026-12-22 · Project foundation

OpenAI Codex assisted with implementing the foundation using the developer-approved technology stack and project scope.

Assistance included dependency configuration, Spring Boot setup, request handling, PostgreSQL/PostGIS initialization, Docker configuration, monitoring, CI, automated tests, and technical documentation.

The standard Maven scripts were generated using the Apache Maven Wrapper plugin.

Verification covered Java and Docker builds, Testcontainers, local endpoints, monitoring, database failure recovery, and persistence across normal Compose restarts.

All 11 foundation tests passed.
