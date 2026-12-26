# Accio Delivery Platform — Architecture

See **[README.md](README.md)** for setup, environment variables, API contract, test instructions, and AI usage log.

---

## 1. High-Level System Architecture

```mermaid
flowchart LR
    C["Customer / Web / Mobile"]
    Rest["Restaurant App"]
    Rid["Rider App"]
    Pay["Mock Payment Provider"]
    Adm["Ops Admin"]
    LLM["OpenAI-Compatible LLM (Optional)"]

    subgraph App["Spring Boot 3.5 API (Java 21)"]
        Sec["JwtAuthenticationFilter + RateLimitFilter"]
        Ctrl["REST Controllers & /docs (OpenAPI)"]
        OrdSvc["OrderService + OrderStateMachine"]
        PaySvc["PaymentWebhookService"]
        RidSvc["RiderService"]
        Disp["DispatchService + DispatchScoringService + SurgeService"]
        Trk["TrackingService (SSE + STOMP /ws)"]
        Sup["SupportService + SupportTools"]
    end

    MySQL[("MySQL 8 / TiDB (ACID + Row Locks)")]
    Redis[("Redis 7 / Upstash (GEO + ZSET + Lua)")]

    C -->|"REST + SSE /track + STOMP /ws"| Sec
    Rest -->|"REST (ACCEPTED / READY)"| Sec
    Rid -->|"GPS Pings + Offer Accept"| Sec
    Pay -->|"POST /api/payments/webhook (HMAC)"| Sec
    Adm -->|"GET /api/ops/delays, /surge"| Sec

    Sec --> Ctrl
    Ctrl --> OrdSvc
    Ctrl --> PaySvc
    Ctrl --> RidSvc
    Ctrl --> Disp
    Ctrl --> Sup
    OrdSvc --> Trk
    PaySvc --> Trk
    RidSvc --> Trk
    Disp --> Trk

    OrdSvc --> MySQL
    PaySvc --> MySQL
    Disp --> MySQL
    Sup --> MySQL
    Sup -.->|"Tool-calling loop"| LLM

    Sec -->|"Lua rate limit"| Redis
    RidSvc -->|"GEOADD + ZADD"| Redis
    Disp -->|"GEORADIUS + SET NX PX Lock"| Redis
    Trk -->|"Read live coords"| Redis
```

---

## 2. End-to-End Order & Dispatch Flow

```mermaid
sequenceDiagram
    participant C as Customer
    participant API as Spring Boot API
    participant DB as MySQL (InnoDB)
    participant R as Redis (GEO + Locks)
    participant P as Payment Provider
    participant Rest as Restaurant
    participant Rid as Rider

    C->>API: POST /api/orders (Idempotency-Key)
    API->>DB: Insert order (PLACED, PENDING) + unique (customer_id, key)
    API-->>C: 201 Created {id, status: PLACED, total}

    P->>API: POST /api/payments/webhook (X-Signature)
    API->>API: Verify HMAC-SHA256 over raw bytes + 300s window
    API->>DB: Insert event.id PK + mark payment_status=PAID (FOR UPDATE)
    API-->>P: 200 OK {status: processed}

    Rest->>API: POST /api/orders/{id}/status {ACCEPTED}
    API->>DB: Verify PAID + transition PLACED -> ACCEPTED
    Rest->>API: POST /api/orders/{id}/status {READY}
    API->>DB: Transition ACCEPTED -> READY (afterCommit trigger)

    API->>R: Acquire lock:dispatch:order:{id} + GEORADIUS (surge radius)
    API->>DB: Create PENDING DispatchOffer (expires +30s)
    Rid->>API: GET /api/riders/{id}/offers
    API-->>Rid: {offers: [{offer_id, order_id}]}
    Rid->>API: POST /api/riders/{id}/offers/{offerId}/accept
    API->>R: Lock order:{id} then rider:{id}
    API->>DB: FOR UPDATE order + rider, assign & increment active_order_count
    API-->>C: SSE / WebSocket event rider_assigned + ETA

    Rid->>API: POST /api/riders/{id}/location {lat, lng}
    API->>R: GEOADD riders:geo + ZADD riders:heartbeat
    API-->>C: SSE / WebSocket event location + updated ETA

    Rid->>API: POST /api/orders/{id}/status {PICKED_UP -> DELIVERED}
    API->>DB: Update status + decrement active_order_count
```

---

## 3. Order State Machine

```mermaid
stateDiagram-v2
    [*] --> PLACED
    PLACED --> ACCEPTED: RESTAURANT / ADMIN (requires PAID)
    PLACED --> CANCELLED: CUSTOMER / RESTAURANT / ADMIN
    ACCEPTED --> READY: RESTAURANT / ADMIN (triggers dispatch)
    ACCEPTED --> CANCELLED: CUSTOMER / RESTAURANT / ADMIN
    READY --> PICKED_UP: Assigned RIDER / ADMIN
    READY --> CANCELLED: RESTAURANT / ADMIN
    PICKED_UP --> DELIVERED: Assigned RIDER / ADMIN
    PICKED_UP --> CANCELLED: ADMIN only
    DELIVERED --> [*]
    CANCELLED --> [*]
```

---

## 4. Data Model

### Relational Schema (MySQL 8 / Flyway `V1__init_schema.sql`)

```mermaid
erDiagram
    users ||--o{ restaurants : owns
    users ||--o| riders : "profile for"
    users ||--o{ orders : places
    restaurants ||--o{ orders : receives
    riders ||--o{ orders : delivers
    orders ||--|{ order_items : contains
    orders ||--o{ order_status_history : logs
    orders ||--o{ dispatch_offers : "offered via"
    riders ||--o{ dispatch_offers : receives

    users {
        varchar id PK
        varchar email UK
        varchar password_hash
        varchar full_name
        varchar role
        timestamp created_at
    }
    restaurants {
        varchar id PK
        varchar owner_user_id FK
        varchar name
        double lat
        double lng
        boolean active
    }
    riders {
        varchar id PK
        varchar user_id FK
        int capacity
        int active_order_count
        boolean online
        double last_lat
        double last_lng
        timestamp last_seen_at
    }
    orders {
        varchar id PK
        varchar customer_id FK
        varchar restaurant_id FK
        varchar rider_id FK
        varchar idempotency_key
        varchar request_hash
        varchar status
        varchar payment_status
        varchar payment_event_id
        decimal total
        double dropoff_lat
        double dropoff_lng
        int dispatch_attempts
    }
    order_items {
        bigint id PK
        varchar order_id FK
        varchar name
        int quantity
        decimal unit_price
    }
    order_status_history {
        bigint id PK
        varchar order_id FK
        varchar from_status
        varchar to_status
        varchar actor_id
        varchar actor_role
        varchar reason
        timestamp created_at
    }
    dispatch_offers {
        varchar id PK
        varchar order_id FK
        varchar rider_id FK
        varchar status
        double distance_km
        timestamp offered_at
        timestamp expires_at
        timestamp responded_at
    }
    payment_webhook_events {
        varchar id PK
        varchar event_type
        varchar order_id
        decimal amount
        text raw_payload
        varchar signature_header
        varchar processed_status
        timestamp received_at
    }
```

Key uniqueness & indexing decisions:
- `orders`: `UNIQUE (customer_id, idempotency_key)` prevents duplicate orders per customer even under concurrent retries.
- `payment_webhook_events`: `id` (provider event ID) is the `PRIMARY KEY`, guaranteeing idempotent webhook processing.
- `dispatch_offers`: indexed on `(rider_id, status, expires_at)`, `(order_id, status)`, and `(status, expires_at)` for fast polling and expiry sweeps.

### Redis Keyspace

| Key Pattern | Type | Purpose |
|---|---|---|
| `riders:geo` | `GEO` (`ZSET`) | Spatial index of online riders (`lng`, `lat`) for `GEORADIUS` search |
| `riders:heartbeat` | `ZSET` | Maps `riderId` → last ping epoch ms; evicted when older than 60s |
| `riders:meta:{riderId}` | `HASH` | Latest `lat`, `lng`, `last_seen_ms` snapshot for tracking/support tools |
| `lock:dispatch:order:{orderId}` | `STRING` | Distributed lock (`SET NX PX` + owner-checked Lua unlock) serializing dispatch/accept |
| `lock:dispatch:rider:{riderId}` | `STRING` | Distributed lock protecting rider capacity checks |
| `ratelimit:{bucket}:{subject}` | `STRING` | Atomic Lua `INCR` + `PEXPIRE` fixed-window counter per user/IP & route bucket |

*(When `REDIS_ENABLED=false`, `InMemoryRiderLocationStore`, `InMemoryDispatchLockService`, and `InMemoryRateLimiterService` swap in automatically via `@ConditionalOnProperty` for self-contained tests and local dev.)*

---

## 5. Concurrency, Reliability & Security Design

- **Deadlock-free dual locking:** `acceptOffer` always acquires `order:{orderId}` before `rider:{riderId}` (both Redis distributed lock and InnoDB `SELECT ... FOR UPDATE`), guaranteeing:
  - Never two riders assigned to one order.
  - Never more active orders than a rider's `capacity`.
- **Two-pass dispatch with re-offer fallback:**
  - *Pass 1* offers exclusively to online riders not yet offered this order (enforcing 30s failover to the next nearest rider).
  - *Pass 2* only runs if no un-offered riders exist, re-offering eligible riders whose previous offer expired (either after the 30s cooldown or immediately after a fresh location ping returning online).
- **Route-aware batching & surge:**
  - `DispatchScoringService` evaluates riders with `0 < active_order_count < capacity` against pickup gap (`≤ 1.5 km`), dropoff gap (`≤ 3.0 km`) or bearing alignment (`≤ 45°`), and bounded detour (`≤ 3.5 km`).
  - `SurgeService` computes `effective_demand / max(available_riders, 0.5)`, dynamically expands the search radius under spikes, slightly relaxes batching thresholds (up to +25%), and orders pending dispatch oldest-first.
- **Idempotency:** Orders pair client-supplied `Idempotency-Key` with a server-computed SHA-256 `request_hash` (`200` replay on match, `409 IDEMPOTENCY_KEY_REUSED` on mismatch). Webhooks deduplicate on provider `event.id` PK.
- **Webhook security:** `PaymentWebhookController` reads raw `byte[]` before JSON parsing, verifies `t=<unix>,v1=<hex>` using `HmacSHA256` with `MessageDigest.isEqual` (constant-time) and a 300s timestamp replay window, and gates `PLACED → ACCEPTED` on `payment_status == PAID`.
- **Grounded AI support (`M7`):** `SupportService` forces tool execution (`get_order_status`, `get_rider_location_and_eta`, `get_order_timeline`, `classify_delay_reason`) scoped strictly to the authorized `order_id` — the LLM can never query another customer's order or invent a status.

---

## 6. Key Engineering Trade-offs

| Decision | Chosen Approach | Trade-off / Alternative |
|---|---|---|
| **Database** | MySQL 8 (Flyway + InnoDB row locks) | MongoDB omitted — orders, payments, and capacity enforcement need ACID transactions and `FOR UPDATE` locking. MongoDB would only make sense later for archiving high-volume raw telemetry. |
| **Geospatial Store** | Redis `GEO` + `ZSET` heartbeat | Faster writes and simpler TTL eviction than MySQL spatial indexes or PostGIS for high-frequency GPS pings; trades off durability (repopulated automatically on next ping). |
| **Dispatch Locking** | Redis distributed lock + DB `PESSIMISTIC_WRITE` | Slightly higher write latency per accept (~ms), but guarantees zero double-assignment even across retries or Redis failover. |
| **Expired Offer Handling** | Two-pass wave (un-offered first, then re-offer fallback) | Slightly more query logic vs. permanent exclusion, but prevents orders from getting permanently stuck in `READY` when riders briefly drop offline. |
| **Live Tracking** | SSE (`/api/orders/{id}/track`) + STOMP WebSocket (`/ws`) | Both supported; SSE is simple HTTP with native auto-reconnect and full ownership auth. STOMP `SimpleBroker` works well on a single instance; multi-instance horizontal scale needs Redis Pub/Sub or a STOMP broker relay. |
| **Rate Limiting** | Atomic Redis Lua fixed-window + fail-open | Very low memory/CPU overhead (1 command per request) vs. sliding-window logs; brief boundary bursts are acceptable, and fail-open keeps Redis blips from taking down auth/orders. |
| **AI Support Mode** | OpenAI-compatible tool-calling + deterministic fallback | Deterministic fallback guarantees M7 remains accurate, fast, and testable even without external API keys or during LLM outages. |
| **H2 in Tests** | H2 (`MODE=MySQL`) + in-memory adapters | Zero-dependency, ~20s `mvn test` runs anywhere; trades off testing real MySQL lock contention / Redis Lua execution (covered instead by `scripts/simulate.py` against live Docker Compose). |
