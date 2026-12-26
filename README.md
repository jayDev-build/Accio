# Accio Delivery Platform

Real-time food delivery, geo-dispatch, signed payment webhooks, live tracking (SSE + WebSocket STOMP), rate limiting, and tool-grounded AI support built with **Java 21**, **Spring Boot 3.5.7**, **MySQL 8** (Flyway + JPA), and **Redis 7** (GEO, heartbeat ZSET, Lua distributed locks, and Lua rate limiting).

For system diagrams, database schema, Redis keyspace, and design trade-offs, see **[ARCHITECTURE.md](ARCHITECTURE.md)**.

### Live Deployment (Render)
- **Base URL:** https://accio-fs3t.onrender.com
- **Swagger UI (`/docs`):** https://accio-fs3t.onrender.com/docs
- **OpenAPI JSON:** https://accio-fs3t.onrender.com/v3/api-docs
- **Health Check:** https://accio-fs3t.onrender.com/api/health

---

## Feature Status

| ID | Requirement | Status | Key Implementation |
|---|---|---|---|
| **M1** | Auth & roles (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`), validation, consistent error JSON | ✅ Done | `SecurityConfig`, `JwtService`, `GlobalExceptionHandler` (incl. 401/403 & `/error`) |
| **M2** | Legal order state machine (`PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`, cancellation rules) & idempotent order creation | ✅ Done | `OrderStateMachine`, `OrderService`, `uk_orders_customer_idempotency` + SHA-256 `request_hash` |
| **M3** | High-frequency rider pings (Redis GEO) & 60s silent offline eviction | ✅ Done | `RedisRiderLocationStore` (`riders:geo`, `riders:heartbeat`), `RiderService.evictStaleRiders()` |
| **M4** | Dispatch on `READY`, nearest rider in radius, 30s timeout failover, race-safe single rider & capacity enforcement | ✅ Done | `DispatchService` (Redis lock + DB `FOR UPDATE`), two-pass re-offer fallback wave for returning riders |
| **M5** | Live tracking (real-time status, rider location, dynamic ETA) | ✅ Done | `TrackingService` — SSE `GET /api/orders/:id/track` & STOMP WebSocket `/ws` → `/topic/orders/{id}` |
| **M6** | Signed payment webhook (raw-body HMAC-SHA256, replay window, idempotent processing, accept gated on `PAID`) | ✅ Done | `PaymentWebhookController` (`byte[]` raw body), `PaymentWebhookService` (`MessageDigest.isEqual`) |
| **M7** | AI support answering *"where is my order?"* / *"why is it late?"* via real tool calls + ops delay classification | ✅ Done | `SupportService` (OpenAI-compatible tool-calling + deterministic fallback), `SupportTools`, `GET /api/ops/delays` |
| **G1** | Integration tests for dispatch races | ✅ Done | `DispatchConcurrencyTest` (10-thread HTTP accept race, 10-thread `dispatchOrder`, capacity, failover, re-offer, batching, surge) + `EndToEndDeliveryFlowTest` + `RiderOfflineEvictionTest` + `RateLimitIntegrationTest` (**11/11 passing**) |
| **G2** | Simulator script (200 orders, 100 moving riders) | ✅ Done | `scripts/simulate.py` (stdlib-only Python 3) |
| **Bonus** | Route-aware batching (2 orders on one route) | ✅ Done | `DispatchScoringService` (pickup gap, dropoff proximity/bearing, bounded detour) |
| **Bonus** | Surge-aware assignment | ✅ Done | `SurgeService` (demand/supply ratio, dynamic radius expansion, oldest-first priority), `GET /api/ops/surge` |
| **Bonus** | Rate limiting | ✅ Done | `RateLimitFilter`, `RedisRateLimiterService` (atomic Lua script, fail-open on Redis outage) + in-memory fallback |
| **Ops** | Cloud Redis TLS & free-tier compatibility | ✅ Done | `REDIS_SSL_ENABLED`, `REDIS_TIMEOUT`, `RIDER_CLEANUP_INTERVAL_MS`, TiDB/Upstash compatible |

> **Known limitations / future hardening**
> - WebSocket STOMP `CONNECT` parses JWT headers when provided, but `SUBSCRIBE /topic/orders/{orderId}` does not yet reject unauthorized subscriptions (SSE `/track` *does* enforce order ownership).
> - WebSocket `SimpleBroker` and `SseEmitter` registries are in-JVM; horizontal scaling across multiple instances requires Redis Pub/Sub fan-out.
> - `handlePaymentSucceeded` checks `amount` when present; enforcing `amount != null` closes the omitted-amount edge case.

---

## Setup

### 1. Environment Configuration (`.env`)
Create a `.env` file in the project root with the variables below (never commit `.env` — it is in `.gitignore`). Spring Boot automatically loads `.env` outside the `test` profile via `spring.config.import: optional:file:.env[.properties]`.

| Variable | Default | Purpose |
|---|---|---|
| `PORT` | `8080` | HTTP server port |
| `DB_URL` | `jdbc:mysql://localhost:3306/accio_delivery?...` | MySQL 8 / TiDB JDBC URL |
| `DB_USER` / `DB_PASSWORD` | `root` / `change_me` | Database credentials |
| `REDIS_HOST` / `REDIS_PORT` | `localhost` / `6379` | Redis host & port |
| `REDIS_PASSWORD` | *(empty)* | Redis password (required for Upstash) |
| `REDIS_SSL_ENABLED` | `false` | Set `true` for TLS Redis (e.g. Upstash `rediss://`) |
| `REDIS_TIMEOUT` | `5s` | Redis command timeout |
| `REDIS_ENABLED` | `true` | `true` for Redis GEO/locks/rate-limiter; `false` for in-memory mode |
| `JWT_SECRET` | *(dev default)* | HMAC secret for JWT signing (≥ 32 bytes in production) |
| `WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | Payment webhook HMAC-SHA256 signing secret |
| `WEBHOOK_TOLERANCE_SECONDS` | `300` | Replay protection window in seconds |
| `EVAL_ENABLED` | `true` | Enables `POST /api/eval/actors` (`404` when `false`) |
| `EVAL_SEED_RIDERS_ONLINE` | `false` | When `false`, riders go online on their first `/location` ping |
| `RIDER_OFFLINE_TIMEOUT_SECONDS` | `60` | Silence duration before eviction from GEO index |
| `RIDER_CLEANUP_INTERVAL_MS` | `5000` | Eviction job interval (set `15000` on Upstash free tier) |
| `DISPATCH_RADIUS_KM` | `10.0` | Base search radius for nearby riders |
| `DISPATCH_OFFER_TIMEOUT_SECONDS` | `30` | Offer acceptance timeout before failover |
| `DISPATCH_BATCHING_ENABLED` | `true` | Enable route-aware 2-order batching |
| `DISPATCH_MAX_BATCH_PICKUP_KM` | `1.5` | Max distance between batched pickup restaurants |
| `DISPATCH_MAX_BATCH_DROPOFF_KM` | `3.0` | Max distance between batched dropoff points |
| `DISPATCH_MAX_BATCH_BEARING_DEG` | `45.0` | Max angular bearing diff for aligned batching |
| `DISPATCH_MAX_BATCH_DETOUR_KM` | `3.5` | Max extra detour km permitted for a batch |
| `SURGE_ENABLED` | `true` | Enable surge multiplier & dynamic radius expansion |
| `SURGE_MAX_MULTIPLIER` | `2.5` | Upper cap on surge multiplier |
| `RATE_LIMIT_ENABLED` | `true` | Enable API rate limiting (`429 RATE_LIMITED`) |
| `RATE_LIMIT_DEFAULT_PER_MINUTE` | `120` | Default per-user/IP quota |
| `RATE_LIMIT_AUTH_PER_MINUTE` | `30` | Per-IP `/api/auth/*` quota |
| `RATE_LIMIT_RIDER_LOCATION_PER_MINUTE` | `600` | Per-rider GPS ping quota |
| `RATE_LIMIT_WEBHOOK_PER_MINUTE` | `300` | Per-IP webhook quota |
| `RATE_LIMIT_SUPPORT_PER_MINUTE` | `20` | Per-user `/api/support/ask` quota |
| `LLM_API_KEY` | *(empty)* | Optional OpenAI-compatible API key; falls back to deterministic tool runner when blank |
| `LLM_BASE_URL` | `https://api.openai.com/v1` | OpenAI-compatible base URL |
| `LLM_MODEL` | `gpt-4o-mini` | Model used for tool-calling support |

### 2. Run with Docker Compose (Recommended Local Stack)
```bash
docker compose up --build
```
- API base URL: `http://localhost:8080`
- OpenAPI / Swagger UI: `http://localhost:8080/docs`
- OpenAPI JSON (Postman importable): `http://localhost:8080/v3/api-docs`

### 3. Run Locally with Maven
Ensure MySQL 8 and Redis 7 are running (or set `REDIS_ENABLED=false` in `.env` for in-memory location/lock/rate-limit stores), then from the project root:
```bash
mvn spring-boot:run
```

### 4. Free-Tier Cloud Deployment Notes
- **Render (Docker) + TiDB Cloud Starter (MySQL-compatible) + Upstash Redis (TLS):**
  - Set `JAVA_TOOL_OPTIONS=-XX:+UseContainerSupport -Xmx320m -Xss512k` to fit within 512 MB RAM.
  - Use a dedicated database name (not `/sys`) in `DB_URL` with `createDatabaseIfNotExist=true&sslMode=VERIFY_IDENTITY&enabledTLSProtocols=TLSv1.2,TLSv1.3&serverTimezone=UTC`, and keep `DB_USER`/`DB_PASSWORD` separate.
  - Set `REDIS_HOST` to the hostname only (no `https://`), `REDIS_PORT=6379`, `REDIS_SSL_ENABLED=true`, `REDIS_PASSWORD=<upstash tcp password>`, and `RIDER_CLEANUP_INTERVAL_MS=15000` to stay within Upstash's 500K commands/month free tier.
  - **Alternative always-on option:** Oracle Cloud Always Free ARM VM running `docker compose up -d` with Caddy for TLS (zero cold starts, no command caps).

---

## Test Logins & Provisioning Actors

The database starts clean with **no hardcoded seed passwords** (avoiding default credentials). Provision actors dynamically in seconds:

### Option A — Automated Eval Hook (Riders, Restaurants, Customers)
When `EVAL_ENABLED=true`:
```http
POST /api/eval/actors
Content-Type: application/json

{
  "riders": 2,
  "restaurants": 1,
  "customers": 1,
  "near": { "lat": 28.6139, "lng": 77.2090 },
  "rider_capacity": 2
}
```
Returns ready-to-use JWT tokens:
```json
{
  "riders": [{ "id": "rider_...", "token": "<jwt>", "capacity": 2 }],
  "restaurants": [{ "id": "rest_...", "token": "<jwt>" }],
  "customers": [{ "id": "cust_...", "token": "<jwt>" }]
}
```

### Option B — Register / Login (including `ADMIN`)
```http
POST /api/auth/register
Content-Type: application/json

{
  "email": "admin@accio.local",
  "password": "password123",
  "full_name": "Ops Admin",
  "role": "ADMIN"
}
```
Then log in via `POST /api/auth/login` with `{"email": "admin@accio.local", "password": "password123"}`. Supported roles: `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`.

---

## API Contract & Required Tool Names

All JSON fields use `snake_case`.

| Method & Path | Auth | Contract / Purpose |
|---|---|---|
| `POST /api/eval/actors` | Public if `EVAL_ENABLED=true` (`404` otherwise) | Test actor provisioning returning `{riders, restaurants, customers}` with JWTs |
| `POST /api/orders` | `CUSTOMER` / `ADMIN` + `Idempotency-Key` header | Idempotent order creation; returns `id`, `status`, `total` (replay returns `200`, `Idempotency-Replayed: true`; conflicting payload returns `409`) |
| `GET /api/orders` | Authenticated (scoped by role) | List orders |
| `GET /api/orders/{id}` | Owner / assigned rider / offered rider / `ADMIN` | Order details including `id`, `status`, `total`, `eta_seconds`, `rider_location` |
| `POST /api/orders/{id}/status` | Role-checked owner / assigned rider / `ADMIN` | Legal state transitions (`ACCEPTED` requires `payment_status == PAID`; `READY` triggers dispatch) |
| `GET /api/orders/{id}/track` | Owner / assigned rider / `ADMIN` (Bearer or `?token=<jwt>`) | SSE stream (`snapshot`, `status`, `payment_succeeded`, `payment_failed`, `rider_assigned`, `location`) with dynamic ETA |
| `POST /api/riders/{id}/location` | Matching `RIDER` / `ADMIN` | GPS ping stored in Redis GEO + heartbeat ZSET (60s offline TTL) |
| `GET /api/riders/{id}/offers` | Matching `RIDER` / `ADMIN` | Returns `{"offers": [{"offer_id", "order_id"}]}` |
| `POST /api/riders/{id}/offers/{offerId}/accept` | Matching `RIDER` / `ADMIN` | Concurrency-safe accept enforcing single rider per order & rider capacity |
| `POST /api/payments/webhook` | Public, HMAC-SHA256 `X-Signature` | Raw-body verification, `300s` replay window, idempotent via `payment_webhook_events.id` |
| `POST /api/support/ask` | Owner / `ADMIN` | Tool-grounded Q&A returning `answer`, `order_status`, `is_delayed`, `delay_reason`, `tool_calls`, `mode` |
| `GET /api/ops/delays` | `ADMIN` | Active orders grouped by delay reason |
| `GET /api/ops/surge` | `ADMIN` | Live surge multiplier & demand/supply metrics (optional `?lat=&lng=`) |
| `POST /api/auth/register` | Public | Register user account |
| `POST /api/auth/login` | Public | Login and obtain JWT |
| `GET /api/auth/me` | Authenticated | Current user profile |
| `GET /api/restaurants` | Public | List active restaurants |
| `GET /api/restaurants/{id}` | Public | Restaurant details |
| `GET /api/health` | Public | Health check |
| `GET /docs` | Public | Swagger UI / OpenAPI docs (`/v3/api-docs` for raw JSON) |

### WebSocket (STOMP) Live Tracking
- **Endpoint:** `ws://<host>:8080/ws`
- **STOMP `CONNECT` header:** `Authorization: Bearer <jwt>`
- **Subscribe destination:** `/topic/orders/{orderId}`
- **Payload:** Identical `TrackingEvent` JSON emitted by SSE (`event_type`, `order_id`, `status`, `payment_status`, `rider_id`, `rider_lat`, `rider_lng`, `rider_online`, `distance_km`, `eta_seconds`, `timestamp`).

### Payment Webhook Signing (`M6`)
```text
X-Signature: t=<unix_seconds>,v1=<lowercase_hex_HMAC_SHA256(secret, "<t>.<raw_body>")>
```
Default test secret: `whsec_aiopen_r2_test` (via `WEBHOOK_SECRET`).

### AI Support Tool Names (`M7`)
`POST /api/support/ask` invokes these exact tools against live DB/Redis data (never inventing a status):
- `get_order_status`
- `get_rider_location_and_eta`
- `get_order_timeline`
- `classify_delay_reason`

When `LLM_API_KEY` is configured, an OpenAI-compatible tool-calling loop executes them (`"mode": "llm"`). When absent or unavailable, the deterministic runner executes the exact same 4 tools (`"mode": "deterministic_tools"`).

### Consistent Error Format (`M1`)
All error responses (including Spring Security `401`/`403` and rate-limit `429`) return:
```json
{
  "timestamp": "2026-12-26T13:50:00Z",
  "status": 409,
  "error": "Conflict",
  "code": "INVALID_STATE_TRANSITION",
  "message": "Cannot transition order from PLACED to READY",
  "path": "/api/orders/ord_123/status",
  "details": {}
}
```

---

## Testing & Verification

### Automated Tests (`G1`)
Runs self-contained on H2 (MySQL compatibility mode) with in-memory location, lock, and rate-limiter stores (`-Dspring.profiles.active=test`):
```bash
mvn test
```
Latest verified run: **11/11 tests passing, 0 failures, 0 errors**.
- `EndToEndDeliveryFlowTest`: eval actors, 401 format, GPS pings, idempotency, state machine, payment gate, HMAC webhook verification/dedupe, auto-dispatch, offer accept, AI tool calls, delivery, SSE stream.
- `DispatchConcurrencyTest`: 2-thread and 10-thread HTTP accept races, 10-thread parallel `dispatchOrder`, capacity enforcement, offer expiry failover, two-pass re-offer fallback wave, route-aware batching, surge detection.
- `RiderOfflineEvictionTest`: 60s silent eviction from GEO index.
- `RateLimitIntegrationTest`: `429 RATE_LIMITED`, `Retry-After`, `X-RateLimit-*` headers.

### Load & Mobility Simulator (`G2`)
Standard-library Python 3 script (no `pip install` needed) creating **200 orders** and **100 moving riders**:
```bash
python scripts/simulate.py --base-url http://localhost:8080 --orders 200 --riders 100
```
Prints created/delivered counts, idempotency replays, webhook count, GPS pings, `429` count, double-assignment check (expected `0`), max concurrent rider load vs capacity, and p50/p95/p99 latencies.

---

## AI Usage Log

This project was built with AI coding assistance (Antigravity / Gemini) directed, tested, and verified interactively by the developer:

| Area | How AI Assisted | How It Was Verified / Fixed |
|---|---|---|
| **Architecture & Scaffolding** | Generated Spring Boot 3.5 project layout, `pom.xml`, Flyway `V1__init_schema.sql`, Docker Compose, and layered package structure | Verified clean Maven compilation (Java 21) and Flyway schema migration against H2 MySQL mode and live MySQL 8 |
| **Core Backend (`M1`–`M7`)** | Implemented JWT security, uniform error envelope, state machine, Redis GEO + Lua lock services, dispatch engine, raw-body HMAC webhook verification, SSE/STOMP tracking, and tool-calling support agent | Fixed `GeoOperations.remove` `String[]` varargs type mismatch; fixed post-commit `DispatchService` transaction propagation (`PROPAGATION_REQUIRES_NEW`) caught by E2E tests |
| **Troubleshooting & Hardening** | Diagnosed MySQL password mismatch (`.env` import), `/error` masking as `401` when Redis was offline, Upstash TLS (`REDIS_SSL_ENABLED`), and permanently skipped riders after offer expiry | Added `"/error"` to `permitAll()`, fail-open Redis rate limiter, `REDIS_SSL_ENABLED` config, and two-pass re-offer fallback wave; verified live with Postman + `redis-cli` + MySQL |
| **G1 / G2 & Bonus Features** | Implemented route-aware batching (`DispatchScoringService`), surge-aware dispatch (`SurgeService`), Lua/in-memory rate limiting (`RateLimitFilter`), 10-thread race tests, and `scripts/simulate.py` | Isolated test coordinates across cached Spring contexts; verified `py_compile scripts/simulate.py` and `mvn -B test` (11/11 green) |
| **Documentation & Git Hygiene** | Structured `README.md`, `ARCHITECTURE.md`, and staged commits | Confirmed all required endpoints and tool names verbatim against source controllers and ensured `.env` stays gitignored with no secrets committed |
