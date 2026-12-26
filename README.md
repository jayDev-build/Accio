# Accio Delivery Platform

Real-time food delivery, geo-dispatch, payment webhooks, live tracking, and tool-grounded AI support built with **Java 21**, **Spring Boot 3.5**, **MySQL 8**, **Redis 7**, **WebSocket (STOMP)**, and **Server-Sent Events (SSE)**.

## Why MySQL + Redis (No MongoDB)
- **MySQL 8** stores transactional entities (users, restaurants, riders, orders, items, status history, dispatch offers, payment webhook events) where ACID transactions and pessimistic row locks (`SELECT ... FOR UPDATE`) guarantee safe state transitions and zero double-assignment.
- **Redis 7** handles high-frequency rider GPS pings (`GEOADD` / `GEORADIUS`), 60-second heartbeat tracking (`ZSET` timestamps), and distributed locks (`SET NX PX` + Lua unlock) for parallel dispatch safety.
- MongoDB is not required for the core transactional or geospatial workloads, so it is omitted to keep operations lean. It can be added later if long-term unstructured telemetry/audit archiving is needed.

---

## Quick Start (Docker Compose)

```bash
docker compose up --build
```

Default environment configuration in `docker-compose.yml`:
- API base URL: `http://localhost:8080`
- OpenAPI / Swagger UI: `http://localhost:8080/docs`
- OpenAPI JSON: `http://localhost:8080/v3/api-docs`
- `EVAL_ENABLED=true`
- `WEBHOOK_SECRET=whsec_aiopen_r2_test`
- `REDIS_ENABLED=true`

### Local Maven Run (without Docker app container)
Ensure MySQL 8 and Redis 7 are running locally, copy `.env.example` or export env vars, then:

```bash
mvn spring-boot:run
```

### Run Automated Tests
Tests run self-contained on H2 (MySQL compatibility mode) with an in-memory location/lock store profile (`-Dspring.profiles.active=test`):

```bash
mvn test
```

---

## Required API Contract & Test Hooks

All JSON fields use `snake_case`.

| Method & Path | Auth | Description |
|---|---|---|
| `POST /api/eval/actors` | Public when `EVAL_ENABLED=true` (404 otherwise) | Creates riders, restaurants, and customers with JWT tokens |
| `POST /api/orders` | `CUSTOMER` / `ADMIN` + `Idempotency-Key` header | Idempotent order creation; returns `id`, `status`, `total` |
| `GET /api/orders/:id` | Owner / Assigned rider / `ADMIN` | Order details including `id`, `status`, `total`, `eta_seconds`, `rider_location` |
| `POST /api/orders/:id/status` | Role-checked owner / assigned rider / `ADMIN` | State machine transitions (`PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`, cancellations) |
| `POST /api/riders/:id/location` | Matching `RIDER` / `ADMIN` | High-frequency GPS ping stored in Redis GEO + heartbeat ZSET (60s offline eviction) |
| `GET /api/riders/:id/offers` | Matching `RIDER` / `ADMIN` | Returns `{"offers": [{"offer_id", "order_id"}]}` |
| `POST /api/riders/:id/offers/:offerId/accept` | Matching `RIDER` / `ADMIN` | Concurrency-safe offer acceptance enforcing single rider per order & rider capacity |
| `GET /api/orders/:id/track` | Owner / Assigned rider / `ADMIN` (`Authorization` header or `?token=<jwt>`) | SSE stream (`snapshot`, `status`, `payment_succeeded`, `rider_assigned`, `location`) with dynamic ETA |
| `POST /api/payments/webhook` | HMAC-SHA256 `X-Signature` header | Verifies signature over raw body, processes idempotently |
| `POST /api/support/ask` | Authenticated owner / `ADMIN` | Tool-grounded Q&A (`get_order_status`, `get_rider_location_and_eta`, `get_order_timeline`, `classify_delay_reason`) |
| `GET /api/ops/delays` | `ADMIN` | Active orders grouped by classified delay reason |
| `GET /api/ops/surge` | `ADMIN` | Live surge multiplier, demand/supply ratio, and effective dispatch radius |
| `GET /docs` | Public | Swagger UI / OpenAPI documentation |

### Auth & Helper Endpoints
- `POST /api/auth/register`
- `POST /api/auth/login`
- `GET /api/auth/me`
- `GET /api/restaurants`
- `GET /api/orders`
- `GET /api/health`

---

## Live Tracking Channels (M5)

### 1. Server-Sent Events (SSE)
```http
GET /api/orders/{orderId}/track
Authorization: Bearer <jwt>
```
(Browser `EventSource` clients may pass `?token=<jwt>` instead of the header.)

Events emitted:
- `snapshot`: initial state immediately upon subscribe
- `status`: order status transitions
- `payment_succeeded` / `payment_failed`: payment webhook updates
- `rider_assigned`: when a rider accepts an offer
- `location`: every rider GPS ping with recalculated `distance_km` and `eta_seconds`

Keep-alive comments (`: keep-alive`) are sent every 15 seconds.

### 2. WebSocket (STOMP)
- **Endpoint**: `ws://<host>:8080/ws`
- **Connect header**: `Authorization: Bearer <jwt>`
- **Subscribe destination**: `/topic/orders/{orderId}`
- **Payload**: Identical JSON `TrackingEvent` schema as SSE:
  ```json
  {
    "event_type": "location",
    "order_id": "ord_...",
    "status": "PICKED_UP",
    "payment_status": "PAID",
    "rider_id": "rider_...",
    "rider_lat": 28.6140,
    "rider_lng": 77.2091,
    "rider_online": true,
    "distance_km": 1.24,
    "eta_seconds": 179,
    "timestamp": "2026-12-24T08:00:00Z"
  }
  ```

---

## Payment Webhook Signing (M6)

Header format:
```
X-Signature: t=<unix_seconds>,v1=<lowercase_hex_HMAC_SHA256(secret, "<t>.<raw_body>")>
```
Default test secret: `whsec_aiopen_r2_test` (configured via `WEBHOOK_SECRET`).

- Verified in constant time over the **raw request bytes**.
- Replay protection window: `WEBHOOK_TOLERANCE_SECONDS` (default `300` seconds).
- Event IDs are persisted in `payment_webhook_events` so duplicate deliveries return `200 OK` with `{"status": "duplicate"}`.
- Orders cannot transition `PLACED → ACCEPTED` until `payment_status == PAID`.

---

## Consistent Error Format (M1)

Every error response (including 401/403 from Spring Security) returns:
```json
{
  "timestamp": "2026-12-24T08:00:00Z",
  "status": 409,
  "error": "Conflict",
  "code": "INVALID_STATE_TRANSITION",
  "message": "Cannot transition order from PLACED to READY",
  "path": "/api/orders/ord_123/status",
  "details": {}
}
```

---

## Environment Variables

| Variable | Default | Purpose |
|---|---|---|
| `PORT` | `8080` | HTTP server port |
| `DB_URL` | `jdbc:mysql://localhost:3306/accio_delivery?...` | MySQL JDBC URL |
| `DB_USER` / `DB_PASSWORD` | `root` / `root` | MySQL credentials |
| `REDIS_HOST` / `REDIS_PORT` | `localhost` / `6379` | Redis connection |
| `REDIS_ENABLED` | `true` | Use Redis GEO + Lua locks (`false` for in-memory test profile) |
| `JWT_SECRET` | *(dev default)* | HMAC secret for JWT signing (≥ 32 bytes in prod) |
| `WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | Payment webhook HMAC-SHA256 secret |
| `WEBHOOK_TOLERANCE_SECONDS` | `300` | Max timestamp skew for webhook replay defense |
| `EVAL_ENABLED` | `true` | Enables `POST /api/eval/actors` |
| `EVAL_SEED_RIDERS_ONLINE` | `false` | When `false`, riders go online on their first `/location` ping |
| `RIDER_OFFLINE_TIMEOUT_SECONDS` | `60` | Silence duration before riders are marked offline & evicted from GEO |
| `DISPATCH_RADIUS_KM` | `10.0` | Base search radius for nearby riders |
| `DISPATCH_OFFER_TIMEOUT_SECONDS` | `30` | Offer acceptance timeout before moving to next rider |
| `DISPATCH_BATCHING_ENABLED` | `true` | Enable route-aware 2-order batching for riders with spare capacity |
| `DISPATCH_MAX_BATCH_PICKUP_KM` | `1.5` | Max distance between batched pickup restaurants |
| `DISPATCH_MAX_BATCH_DROPOFF_KM` | `3.0` | Max distance between batched dropoff locations |
| `DISPATCH_MAX_BATCH_BEARING_DEG` | `45.0` | Max angular bearing difference for route-aligned batching |
| `DISPATCH_MAX_BATCH_DETOUR_KM` | `3.5` | Max extra detour km permitted for a batched route |
| `SURGE_ENABLED` | `true` | Enable demand/supply surge multiplier & dynamic radius expansion |
| `SURGE_MAX_MULTIPLIER` | `2.5` | Upper cap on surge multiplier |
| `RATE_LIMIT_ENABLED` | `true` | Enable Redis Lua / in-memory API rate limiting (`429 RATE_LIMITED`) |
| `RATE_LIMIT_DEFAULT_PER_MINUTE` | `120` | Default per-user/IP request quota per minute |
| `RATE_LIMIT_AUTH_PER_MINUTE` | `30` | Per-IP `/api/auth/*` quota per minute |
| `RATE_LIMIT_RIDER_LOCATION_PER_MINUTE` | `600` | Per-rider GPS ping quota per minute |
| `RATE_LIMIT_WEBHOOK_PER_MINUTE` | `300` | Per-IP payment webhook quota per minute |
| `RATE_LIMIT_SUPPORT_PER_MINUTE` | `20` | Per-user `/api/support/ask` quota per minute |
| `LLM_API_KEY` | *(empty)* | Optional OpenAI-compatible API key for `/api/support/ask`; when empty, uses deterministic tool-calling runner |
| `LLM_BASE_URL` | `https://api.openai.com/v1` | OpenAI-compatible base URL |
| `LLM_MODEL` | `gpt-4o-mini` | Model name for tool-calling support agent |

---

## Advanced Features & Load Simulator (G1, G2, Bonus)

- **Route-aware batching**: `DispatchScoringService` evaluates busy riders (`activeOrderCount < capacity`) for compatible pickup proximity, dropoff corridor/bearing alignment, and bounded detour km before batching a second order onto the same rider.
- **Surge-aware assignment**: `SurgeService` calculates live demand/supply ratios around each restaurant, expands dispatch search radius during spikes, slightly relaxes batching thresholds (+25% max), and prioritizes older unassigned `READY` orders first. Inspect via `GET /api/ops/surge`.
- **Rate limiting**: `RateLimitFilter` enforces per-user/per-IP fixed-window quotas backed by an atomic Redis Lua script (`RedisRateLimiterService`) with an in-memory fallback when `REDIS_ENABLED=false`, emitting `X-RateLimit-*` headers and `429 RATE_LIMITED` using the standard error format.
- **G1 Dispatch race tests**: `DispatchConcurrencyTest` covers 2-thread and 10-thread HTTP accept races, 10-thread parallel `dispatchOrder` uniqueness, capacity enforcement, offer expiration failover, route-aware batching, and surge calculation.
- **G2 Simulator script**: Standard-library Python script spawning **200 orders** and **100 moving riders** (pings GPS, signs webhooks, progresses deliveries, checks double-assignment and capacity invariants, prints p50/p95/p99 latencies):
  ```bash
  python scripts/simulate.py --base-url http://localhost:8080 --orders 200 --riders 100
  ```
  *(Tip: if running the simulator against a server with rate limiting on, raise `RATE_LIMIT_WEBHOOK_PER_MINUTE` or disable rate limiting for load tests.)*
