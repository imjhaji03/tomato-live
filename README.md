# Tomato Live

Tomato Live is a delivery API backend that assigns orders to nearby riders under concurrent demand. It supports signed payments, durable dispatch, live delivery tracking and customer support grounded in order data. Java 21 and Spring Boot provide the API and background workers. PostgreSQL/PostGIS, Flyway, Docker Compose, nginx and Cloudflare Workers AI complete the stack.

The backend passed local checks for all mandatory features, dispatch race tests, the traffic simulator, two-order batching, surge-aware assignment and rate limiting. Public hosting remains pending. [Architecture](ARCHITECTURE.md) · [Deployment](DEPLOYMENT.md)

## Local start

Use Docker with Linux containers and Docker Compose. From the repository root, copy [.env.example](.env.example) to `.env`. Set distinct random values for `DB_PASSWORD`, `DB_ADMIN_PASSWORD`, `JWT_SIGNING_KEY`, `PAYMENT_WEBHOOK_SECRET`, `METRICS_TOKEN` and `GRAFANA_ADMIN_PASSWORD`. The JWT key must be 32 random bytes encoded as 64 hexadecimal characters. Keep existing credentials when reusing an initialized database volume. Use the exact organizer-provided payment key in the evaluation environment.

For live support, set `CLOUDFLARE_ACCOUNT_ID` and `CLOUDFLARE_API_TOKEN`. The default model is `@cf/meta/llama-3.3-70b-instruct-fp8-fast`. Without credentials the endpoint returns a deterministic answer from the same authorized data. The example file also documents optional admin access, metrics, and dispatch settings.

```sh
docker compose config -q
docker compose up -d --build --wait
```

Open [Swagger UI](http://127.0.0.1:8080/docs). The schema is at [/v3/api-docs](http://127.0.0.1:8080/v3/api-docs). The app defaults to loopback port 8080. Flyway applies migrations V1–V8 automatically. `docker compose down` retains the database volume. The separate production configuration adds TLS and enables dispatch, batching, surge and rate limiting. [Deployment guide](DEPLOYMENT.md)

### Evaluation configuration

Keep credentials in a restricted, ignored `.env` or inject them through the deployment environment. Leave the public template blank for credential fields. Set `PAYMENT_WEBHOOK_SECRET` to the exact value supplied by the hackathon organizers for evaluation, and use a separate generated value for local development. Validate Compose with `config -q` to avoid printing resolved secrets.

```dotenv
EVALUATION_MODE=true
DISPATCH_ENABLED=true
BATCHING_ENABLED=true
SURGE_ENABLED=true
RATE_LIMIT_ENABLED=true
OFFER_TIMEOUT_SECONDS=30
RIDER_OFFLINE_TIMEOUT_SECONDS=60
```

The public template keeps evaluation and the three optional bonuses off for ordinary local runs. The production Compose profile sets the dispatch, bonus and timing values shown above. Evaluation actor issuance remains opt-in.

## Evaluation and test login

Set `EVALUATION_MODE=true` in the ignored environment file and restart the app with `docker compose up -d --wait app`. Use a dedicated evaluation environment because anyone with network access can generate actors while the switch is on. Disable the switch outside evaluation. Existing tokens remain valid until expiry or actor disablement.

```powershell
$base = 'http://127.0.0.1:8080'
$body = '{"riders":1,"restaurants":1,"customers":1,"near":{"lat":23.2599,"lng":77.4126},"rider_capacity":2}'
$actors = Invoke-RestMethod "$base/api/eval/actors" -Method Post -ContentType application/json -Body $body
```

The response contains `riders`, `restaurants` and `customers` arrays. Entries contain `id` and `token`, with `capacity` also present for riders. Use the corresponding token in Swagger **Authorize** or the `Authorization: Bearer <token>` header. Counts may be 0–1,000 per role and 1–1,500 combined. Rider capacity is 1–20. Evaluator-generated riders start near the given point. For ADMIN, provision an enabled non-evaluation ADMIN identity and run `AdminTokenCommand` from the trusted application container with a configured `ADMIN_TOKEN_SECRET`.

## API contract

JSON write requests require `Content-Type: application/json` and are limited to 4 KiB. Error responses use `application/problem+json` with `status`, `title` and `correlationId`. Expect 401 for missing or invalid credentials, 403 for forbidden access, and 429 with `Retry-After` when an enabled quota is exceeded.

| Method and path | Authorization and request | Success response |
| --- | --- | --- |
| POST `/api/eval/actors` | Anonymous when enabled. Body above. | 200, actor arrays above |
| POST `/api/orders` | CUSTOMER. Header `Idempotency-Key` (1–256 bytes, nonblank). Body `restaurant_id`, numeric `total`, delivery point and optional `pickup`. | 201, `id`, `status`, `total` |
| GET `/api/orders/{id}` | Owning customer, participating restaurant, active assigned rider or ADMIN. | 200, `id`, `status`, `total`, plus active `rider_id` and `offer_id` |
| POST `/api/orders/{id}/status` | Authorized participant or ADMIN under the transition rules below. Body `status` and optional nonblank `reason` up to 512 characters. | 200, `id`, `status`, `total` |
| POST `/api/riders/{id}/location` | Matching RIDER. Body `lat`, `lng`, optional ISO 8601 `timestamp`. | 200, `status` (`accepted` or `ignored`) and `received_at` |
| GET `/api/riders/{id}/offers` | Matching RIDER. | 200, `{"offers":[{"offer_id":"...","order_id":"..."}]}` |
| POST `/api/riders/{id}/offers/{offerId}/accept` | Matching RIDER. Empty body. | 200, `offer_id` and `order_id` |
| GET `/api/orders/{id}/track` | Owning CUSTOMER. Use a streaming client. | 200, `text/event-stream` with named `snapshot` events |
| POST `/api/payments/webhook` | HMAC signature. Body below. | 200, `{"status":"applied"}` or `{"status":"duplicate"}` |
| POST `/api/support/ask` | Owning CUSTOMER. Body `order_id` and `question` up to 512 characters. | 200, verified answer and metadata below |
| GET `/api/riders/{id}/route` | Matching RIDER. | 200, `stops` with `order_id`, `type` (`PICKUP` or `DELIVERY`), `lat` and `lng` |

### Orders and dispatch

Use a positive `total` below 10¹⁸ with up to six fractional places after removing trailing zeros. For example, send `{"restaurant_id":"<uuid>","total":500,"dropoff":{"lat":23.25,"lng":77.42}}`. Point aliases `delivery` and `destination`, `latitude` and `longitude`, and their flat prefixed forms are accepted when consistent. Omitted pickup uses the restaurant location. Identical normalized creation retries return the original 201. Changed data under the same customer key returns 409.

PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED. The restaurant accepts only after verified payment and then marks READY. The assigned rider records pickup and delivery. The customer, owning restaurant or ADMIN may cancel from PLACED, ACCEPTED or READY. Illegal transitions return 409.

READY enqueues work. Offers expire after 30 seconds by default. Unknown offers return 404. Late, cancelled or ineligible acceptance returns 409. An identical retry for the active assignment succeeds without another allocation. Send rider location every five seconds. Latitude is within −90 to 90 and longitude within −180 to 180. An equal or older device timestamp is ignored without refreshing the server receipt time. Untimestamped updates are accepted. Dispatch excludes riders silent for 60 seconds.

### Payment

Send the exact order UUID and total in `{"id":"<event-id>","type":"payment.succeeded","data":{"order_id":"<uuid>","amount":500}}`. Set `X-Signature: t=<unix-seconds>,v1=<64-hex-digits>`. The HMAC-SHA256 input is the ASCII timestamp, a dot, then the exact raw request bytes. Use the UTF-8 bytes of `PAYMENT_WEBHOOK_SECRET` as the key. The acceptance window is ±300 seconds. For loopback testing, run `pwsh -File testing/pay.ps1 <order-uuid> <total>`. Use `-Https` for a local trusted TLS endpoint and `-Port` for a custom port.

Missing, forged or stale signatures return 401. Invalid data or a mismatched amount returns 400, an unknown order returns 404, and changed bytes under the same event ID or a payment for a cancelled order returns 409. Replay preserves the first payment effect. A successful webhook leaves fulfillment status unchanged.

### Tracking and support

Each SSE snapshot has `order_id`, `status`, `rider_id`, `rider_location` (`lat`, `lng`), `eta_seconds`, `eta_minutes`, `eta_reason`, `location_freshness`, `location_received_at` and `updated_at`. Only accepted assignments expose rider position. Reconnect receives a fresh snapshot. The terminal snapshot closes the stream and hides rider location. Delivered ETA is zero.

Support accepts **Where is my order?** and **Why is my order late?**. The response includes `answer`, `source` (`AI_TOOL_CALLS` or `FALLBACK`), `tools_used`, `order_id`, `status`, `eta_seconds`, `eta_minutes`, `eta_reason`, `delay_reason`, `promised_at` and `is_late`. The model selects `get_order_status` or `get_delay_reason`. The server checks ownership, runs validated calls and renders the answer from persisted facts. Missing promised time never establishes lateness.

## Tests and simulator

Run `sh ./mvnw -B -ntp -itr verify` on Unix or `.\mvnw.cmd -B -ntp -itr verify` in Windows PowerShell with JDK 21 and Docker. Testcontainers uses disposable PostgreSQL/PostGIS. The backend acceptance suite passed 164 tests with zero failures.

The PowerShell runner starts an isolated Compose project, exercises the API, and runs a separate read-only PostgreSQL invariant check. The default profile uses 200 orders and 100 moving riders. The evaluation profile generates 300 orders over 120 seconds with 100 riders.

```powershell
pwsh -NoProfile -File testing/run-load.ps1 -Profile smoke
pwsh -NoProfile -File testing/run-load.ps1 -Profile default
pwsh -NoProfile -File testing/run-load.ps1 -Profile evaluation -Batching -Surge -RateLimit
```

The `batch`, `surge` and `edge` profiles exercise shared routes, radius expansion and expiry/reassignment. Add `-RateLimitProbe` to smoke to exercise quota and refill. Reports are written to ignored `target/simulator/`.

### Verification evidence

The evidence index links to selected build and startup output, the official workload, database invariants, focused scenarios, and the live API acceptance checks. [Verification evidence](docs/evidence/README.md)

### Verified local results

The 25 December 2026 backend acceptance run delivered all 300 orders with 100 riders and finished after 37.148 seconds of drain beyond the 120-second arrival window. It recorded 3,200 location pings, 64 accepted pairs, five successful SSE samples, zero unexpected HTTP errors and zero database violations, including duplicate assignments, duplicate order or payment effects, and slot capacity breaches. The separate default run delivered all 200 orders with zero invariant violations. The focused surge run accepted two offers outside the normal radius.

| Local latency in milliseconds | p50 | p95 | p99 |
| --- | ---: | ---: | ---: |
| HTTP, 21,320 responses | 4.169 | 7.831 | 51.381 |
| READY to first offer | 139.962 | 248.096 | 258.562 |
| READY to acceptance | 587.726 | 1131.796 | 1200.899 |

Measured through loopback TLS on Windows Docker Desktop on a Ryzen 5 5600H. The application and database each had two CPUs, with memory limits of 1 GiB and 2 GiB respectively. Simulated movement was accelerated.

On 26 December 2026, the developer manually exercised the full order lifecycle, including payment replay, forged signature rejection, offer expiry, acceptance of a fresh offer, SSE tracking, delivery and rider capacity release. The developer observed ETA change from 93 to 46 seconds and exercised both live AI support questions. These observations are separate from the automated suite and simulator measurements. [Live API checks](docs/evidence/live-api.md)

## Executable JAR

Build with JDK 21 and the Maven Wrapper. Maven verification requires Docker for the integration tests.

```sh
sh ./mvnw -B -ntp -itr verify
java -jar target/tomato-live-0.1.0.jar
```

On Windows use `.\mvnw.cmd` for the first command. Before running the JAR, export `DB_URL`, `DB_USER`, `DB_PASSWORD`, `JWT_SIGNING_KEY` and `PAYMENT_WEBHOOK_SECRET` in the launch environment. Point `DB_URL` to an initialized PostgreSQL database with PostGIS available and schema `tomato` owned by the application role. The Compose database bootstrap can provision that environment. For a standalone launch, make the database reachable from the JVM. The JAR does not load a Compose `.env` automatically. Configure the optional Cloudflare variables in the same launch environment for live support. Compare any downloaded release JAR with its accompanying SHA-256 checksum.
