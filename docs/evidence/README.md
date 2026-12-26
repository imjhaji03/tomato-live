# Local verification evidence

These extracts document the accepted backend. They contain measured test outcomes and selected log lines. Raw manifests, complete logs, request credentials and machine-specific paths are omitted.

| File | Source |
| --- | --- |
| [Maven summary](maven-summary.txt) | Selected Surefire summary lines and the final build result from `mvnw verify` in the independent submission copy. The build ran 164 tests, including real PostgreSQL/PostGIS integration and concurrency tests. |
| [Official workload](official-workload.json) | Public API simulator and separate read-only PostgreSQL verifier for the 300-order evaluation run. Includes all recorded invariant counters and dispatch percentiles. |
| [Focused scenarios](focused-scenarios.json) | Stored simulator and SQL reports for 30-second expiry and reassignment, batching, surge expansion, and rate-limit recovery. |
| [Startup summary](startup-summary.txt) | Selected health results from the local production Compose startup. |
| [Live API checks](live-api.md) | Recorded local HTTPS acceptance results for Swagger, OpenAPI, signed payments, live AI and SSE. |

## Environment and method

On 25 December 2026 the evaluation simulator sent requests through loopback HTTPS and nginx on Windows Docker Desktop with a Ryzen 5 5600H. Spring Boot and PostgreSQL/PostGIS each had two CPUs. Memory limits were 1 GiB for the app and 2 GiB for the database. The simulator used seed 42, concurrency 24, 100 moving riders, two slots per rider and five-second location pings. It sent 300 orders during a 120-second arrival window and allowed a separate drain period. Batching, surge and rate limiting were enabled.

HTTP latency measures client response time, pooled connections and proxy overhead. Dispatch latency comes from stored database timestamps from READY to first offer and READY to acceptance. The database verification uses the run manifest and `testing/verify.sql` to check historical slot occupation and independent order, payment and assignment counts in one read-only snapshot. Deliberate retries are measured separately from errors.

## Limits

These are isolated local results with accelerated rider movement. They establish neither Internet latency nor a production throughput limit. The official run used the normal search radius. Surge expansion and offer expiry came from separate focused runs. Five SSE streams were sampled during the official workload. The live AI and signed payment checks are functional acceptance evidence. They contain no raw provider response or signed request headers.
