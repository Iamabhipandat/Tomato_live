# Tomato Live — Order Dispatch & Live Tracking Backend

Backend service for high-concurrency food delivery order dispatch, HMAC-verified payment webhooks, Redis GEO rider tracking, real-time SSE order updates with ETA, and grounded AI support.

## Architecture

```text
Client / Evaluator
       │
       ├── REST API (Spring Boot 4, JWT + Role Auth, Rate Limiting)
       │     ├── /api/auth/*        (register, login)
       │     ├── /api/orders/*      (idempotent create, state machine, GET, SSE /track)
       │     ├── /api/payments/webhook  (HMAC-SHA256 + replay check + idempotency)
       │     ├── /api/riders/*      (location pings, offers, atomic accept/decline)
       │     ├── /api/support/ask   (grounded tool-calling AI support)
       │     ├── /api/admin/dashboard
       │     ├── /api/eval/actors   (gated by EVAL_ENABLED=true)
       │     └── /docs              (Swagger UI backed by /v3/api-docs & /openapi.json)
       │
       ├── PostgreSQL + Flyway (users, orders, riders, dispatch_offers, payment_events, dispatch_outbox)
       │     └── Pessimistic row locking (Order -> Rider -> Offer) + CHECK (active_orders <= capacity)
       │
       ├── Redis
       │     ├── GEO index (riders:geo) + last-seen ZSet (riders:last_seen) + 60s TTL hashes
       │     └── Async dispatch queue (dispatch:queue via LPUSH/BRPOP)
       │
       └── Background Dispatch Workers & Sweepers
             ├── Worker pool (never blocks HTTP requests)
             ├── 30s offer timeout sweeper (expires & re-queues next nearest rider)
             ├── Transactional outbox recovery sweeper
             └── 60s offline rider eviction sweeper
```

## Requirements Implemented

- **M1 Auth & Roles:** JWT auth (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`), Jakarta Validation, unified `ApiError` JSON format (`status`, `error`, `message`, `timestamp`). Public `/api/auth/register` always creates `CUSTOMER` to prevent privilege escalation.
- **M2 Order State Machine & Idempotency:** Strict transitions (`PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`, plus cancellation rules). `POST /api/orders` requires `Idempotency-Key`; duplicate replays return the existing order (even under concurrent requests via DB unique constraint + `REQUIRES_NEW` re-read), and mismatched payloads return `409 Conflict`.
- **M3 Rider Locations:** High-frequency GPS pings go directly to Redis `GEOADD` + `ZADD` + `EXPIRE 60s` (`O(log N)`). PostgreSQL sync is throttled to at most once every 20 seconds per rider. Riders silent for >60s are evicted offline.
- **M4 Async Dispatch:** Transitioning an order to `READY` writes a `dispatch_outbox` row and pushes the `orderId` to the Redis queue *after commit*. Background worker threads pick the nearest eligible rider (expanding search radius up to 25 km), create a 30s offer, and a sweeper expires timed-out offers and immediately advances to the next rider.
- **M5 Live Tracking (SSE) & ETA:** `GET /api/orders/{id}/track` streams `snapshot`, `payment_succeeded`, `status_changed`, `order_assigned`, `rider_location` (with live Haversine-based ETA), and `heartbeat` events. Supports both `Authorization: Bearer <token>` and `?token=<jwt>` for browser `EventSource`.
- **M6 Signed Payment Webhooks:** `POST /api/payments/webhook` verifies `X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>` over the **raw body bytes** using constant-time `MessageDigest.isEqual`, enforces 300s replay tolerance, deduplicates `event_id` in `payment_events`, and validates amount against `order.total`. `PLACED → ACCEPTED` is rejected until `paymentStatus == SUCCEEDED`.
- **M7 Grounded AI Support:** `POST /api/support/ask` uses **Google Gemini function calling** (`get_order_status`, `get_rider_location_and_eta`, `get_dispatch_history`, `classify_delay_reason`) against live DB/Redis data and never invents a status. Falls back cleanly to a deterministic grounded tool-calling responder when `GEMINI_API_KEY` is blank or unavailable.
- **G1 Integration Tests:** `TomatoLiveIntegrationTest` covers end-to-end flow, webhook forgery/replay/idempotency, state machine, offline eviction, **parallel double-assignment race**, **parallel rider capacity race**, and **late accept after timeout**.
- **G2 Load Simulator:** `scripts/simulate.py` spawns 100 moving riders and 200 orders end-to-end and asserts zero double assignments and zero capacity overflows.
- **Bonus Features:**
  - **Order Batching:** Riders with `activeOrders < capacity` whose existing route is within `2 km` pickup & dropoff of a new order are marked `batched = true` and given a routing bonus.
  - **Surge-Aware Assignment:** Dynamically computes `surge_factor = waiting_ready_orders / max(available_riders, 1)`; expands search radius and lowers load penalty when demand spikes.
  - **Rate Limiting:** Fixed-window filter protecting auth and API routes, returning `429 Too Many Requests` with `Retry-After`.

## Quick Start

### Option 1: Docker Compose (Recommended)
```bash
cp .env.example .env
docker compose up --build
```
- API base URL: `http://localhost:8080`
- Swagger UI docs: `http://localhost:8080/docs`
- OpenAPI JSON: `http://localhost:8080/v3/api-docs`
- Health check: `http://localhost:8080/actuator/health`

### Option 2: Local Maven Run
Requires Java 17+, PostgreSQL (`Tomato_db`), and Redis (or set `TOMATO_REDIS_ENABLED=false` for local in-memory mode):
```bash
./mvnw spring-boot:run
```

### Run Integration Tests (zero external DB/Redis needed)
Tests use embedded H2 in PostgreSQL compatibility mode:
```bash
./mvnw test
```

### Run the 200-Order / 100-Rider Simulator
```bash
python scripts/simulate.py --url http://localhost:8080 --orders 200 --riders 100
```

## Required Environment Variables (Deployment)

| Variable | Description | Example / Eval Value |
| --- | --- | --- |
| `DB_URL` | PostgreSQL JDBC URL | `jdbc:postgresql://host:5432/tomato` |
| `DB_USERNAME` | DB username | `postgres` |
| `DB_PASSWORD` | DB password | *(secret)* |
| `REDIS_HOST` | Redis host | `redis` |
| `REDIS_PORT` | Redis port | `6379` |
| `JWT_SECRET` | Base64-encoded 256-bit HMAC secret | *(secret)* |
| `PAYMENT_WEBHOOK_SECRET` | Webhook HMAC signing secret | `whsec_aiopen_r2_test` |
| `EVAL_ENABLED` | Enables `POST /api/eval/actors` | `true` |
| `GEMINI_API_KEY` | Optional Gemini API key for AI support (function calling) | *(optional)* |

## Walkthrough Notes (Key Engineering Decisions)

1. **How do you prevent double assignment and capacity overflow?**
   Every `acceptOffer` runs inside a single DB transaction using **strictly ordered pessimistic row locks** (`Order` → `RiderProfile` → `DispatchOffer`). Because every thread acquires locks in the exact same order, deadlocks are prevented. Before assigning, it verifies `order.riderId == null`, `order.status == READY`, and `rider.activeOrders < rider.capacity`. A PostgreSQL `CHECK (active_orders >= 0 AND active_orders <= capacity)` constraint serves as a final database-level safety net.

2. **What happens when a rider accepts after the 30-second timeout?**
   Even if the background timeout sweeper hasn't flipped the row yet, `acceptOffer` checks `offer.expiresAt.isAfter(now)` inside the locked transaction. If expired, it marks the offer `EXPIRED`, re-enqueues the `orderId` to the async queue (after commit) so the next nearest available rider gets offered, and rejects the late accept with `409 Conflict`.

3. **How do location writes scale for 5-second GPS pings?**
   High-frequency pings never hit PostgreSQL directly. Every ping writes in `O(log N)` to Redis `GEOADD riders:geo`, updates `riders:last_seen` (`ZADD`), and refreshes a 60s TTL hash (`rider:meta:{id}`). PostgreSQL's `riders` table is synced at most once every 20 seconds per rider (throttled cold path). Riders silent for >60s are evicted by `ZRANGEBYSCORE` and marked offline.

4. **Why is dispatch never executed inside the HTTP request?**
   When an order moves to `READY`, we write a `dispatch_outbox` record in the same DB transaction and push `orderId` to the Redis queue in `TransactionSynchronization.afterCommit`. Dedicated worker threads consume the queue asynchronously, keeping HTTP latency low and ensuring crash safety (the outbox sweeper replays any `PENDING` rows).
