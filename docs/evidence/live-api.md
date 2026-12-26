# Local HTTPS acceptance results

These outcomes are transcribed from the backend-only acceptance record dated 25 December 2026. The checks ran against the packaged Spring Boot application through nginx and a locally trusted certificate. The production stack ran in an isolated Compose project.

| Check | Observed result |
| --- | --- |
| Swagger and OpenAPI | `/docs` loaded in incognito Chrome with Authorize. The OpenAPI schema listed all 11 operations, including the bonus rider route. |
| Evaluator contract | Role JWTs were issued, order creation returned 201 with `id`, `status` and `total`, and the rider inbox returned `offer_id` and `order_id`. Cross-actor requests were denied. |
| Payment authentication | The externally configured organizer key signed the accepted request. Forged, stale and future signatures returned 401. |
| Payment replay | The signed request returned 200 with `applied`, identical retries returned `duplicate`, and a changed body under the same event ID returned 409. The database contained exactly one applied payment. An unpaid acceptance returned 409. A prior local stack recreation also verified replay durability. |
| Where is my order? | The live Cloudflare Workers AI request returned `AI_TOOL_CALLS` with `get_order_status`. |
| Why is my order late? | The live request returned `AI_TOOL_CALLS` with `get_delay_reason`. The actual order was PLACED with `AWAITING_RESTAURANT_ACCEPTANCE`. One delay classification was persisted across the two requests. |
| Tracking | The owner received rider movement, estimated arrival and terminal snapshots. ETA changed from 313 to 285 seconds after movement. Reconnect received the current terminal state and the stream closed. |

AI tool calls used authorized order data. Mocked-provider and deterministic fallback tests are separate from the two live checks above. This report omits JWTs, signatures, actor and order IDs, and provider account details.

## Developer walkthrough on 26 December 2026

The developer reported exercising order creation through delivery, including replay of a signed payment, rejection of a forged signature, expiry of the initial offer, acceptance of a fresh offer, SSE tracking and slot release after delivery. The observed ETA changed from 93 to 46 seconds. The developer also exercised both live Workers AI questions. These manual observations are separate from the automated and 25 December acceptance results.
