# Tomato Live Architecture

## System Context

Tomato Live is a modular monolith built with Spring Boot. HTTP APIs and background schedulers share a PostgreSQL system of record, while Redis provides low-latency geo lookups and asynchronous dispatch transport.

```mermaid
flowchart LR
    C[Customer] --> API
    R[Restaurant] --> API
    D[Rider] --> API
    A[Admin] --> API

    subgraph Spring["Spring Boot Application"]
        API[REST and SSE Controllers]
        AUTH[JWT and Role Security]
        DOMAIN[Order, Payment, Rider, and Dispatch Services]
        WORKERS[Dispatch Workers and Schedulers]
        AI[Gemini or Grounded Fallback]
    end

    API --> AUTH
    API --> DOMAIN
    DOMAIN --> DB[(PostgreSQL)]
    DOMAIN --> CACHE[(Redis GEO and Queue)]
    WORKERS --> CACHE
    WORKERS --> DB
    DOMAIN --> AI
```

## Runtime Components

| Component | Responsibility |
| --- | --- |
| Controllers | HTTP validation, authentication context, API contracts |
| Domain services | State transitions, authorization, dispatch, payment, rider, and tracking rules |
| JPA repositories | Transactional persistence and row-lock queries |
| PostgreSQL | Durable users, orders, riders, offers, payment events, and outbox |
| Redis location store | Rider GEO index, last-seen data, TTL metadata, and fast nearest-rider search |
| Redis dispatch queue | LPUSH/BRPOP transport for ready order IDs |
| Dispatch worker pool | Drains dispatch work outside HTTP request transactions |
| Schedulers | Expire offers, recover outbox rows, and evict offline riders |
| Tracking hub | In-process SSE fan-out and order event subscriptions |
| AI support | Grounded order tools with optional Gemini function calling |

## Package Boundaries

The code is organized by feature rather than by technical layer:

- `auth`: registration, login, JWT parsing, principal, filter, and role security
- `order`: order entities, DTOs, repository, state machine, idempotency, and tracking snapshots
- `payment`: webhook signature verification, replay protection, and event deduplication
- `rider`: rider profiles, GPS updates, offer listing, and location authorization
- `dispatch`: offers, outbox, queues, assignment, sweeps, and recovery
- `location`: Redis and in-memory implementations behind a location-store port
- `tracking`: ETA calculation and SSE fan-out
- `support`: function-calling AI and deterministic fallback
- `admin` and `eval`: operations visibility and test actor provisioning

This keeps domain behavior isolated while remaining deployable as one process.

## Order Lifecycle

```mermaid
stateDiagram-v2
    [*] --> PLACED
    PLACED --> ACCEPTED: payment succeeded
    PLACED --> CANCELLED
    ACCEPTED --> READY
    ACCEPTED --> CANCELLED
    READY --> PICKED_UP
    READY --> CANCELLED
    PICKED_UP --> DELIVERED
    DELIVERED --> [*]
    CANCELLED --> [*]
```

The state machine is enforced transactionally in `OrderService`. It also validates role ownership for each transition:

- Restaurants may accept and mark orders ready.
- Assigned riders may pick up and deliver.
- Customers may cancel placed or accepted orders.
- Restaurants may cancel; administrators may perform administrative transitions.

## Idempotent Order Creation

`POST /api/orders` requires `Idempotency-Key`. The service:

1. Checks the key for a fast replay.
2. Inserts the order in a separate transaction.
3. Uses the database unique constraint to resolve concurrent duplicate requests.
4. Revalidates customer, restaurant, and total for replay payload equality.
5. Returns `200 OK` for a replay or `201 Created` for a first creation.

Mismatched payloads under an existing key return `409 Conflict`.

## Payment Verification

The webhook uses raw request bytes, not a reserialized JSON body. A signature contains a Unix timestamp and HMAC-SHA256 digest:

```text
X-Signature: t=<timestamp>,v1=<hex digest>
digest = HMAC_SHA256(secret, "<timestamp>.<raw bytes>")
```

The service verifies the timestamp replay window, compares digests in constant time, validates order amount, and inserts a unique `event_id` record. A duplicate event is acknowledged without repeating state changes.

## Location Write Path

High-frequency rider pings are designed as fast Redis writes:

```text
POST /api/riders/{id}/location
        |
        v
GEOADD riders:geo
ZADD riders:last_seen
SET rider:meta:{id} with TTL
        |
        v
Throttled PostgreSQL rider profile synchronization
```

The hot path avoids a database write for every ping. PostgreSQL remains a durable rider profile and capacity system of record. Riders with stale last-seen records are evicted by the offline sweeper.

## Dispatch Flow

```mermaid
sequenceDiagram
    participant Restaurant
    participant Order as Order Service
    participant DB as PostgreSQL
    participant Queue as Redis Queue
    participant Worker as Dispatch Worker
    participant Rider

    Restaurant->>Order: Mark READY
    Order->>DB: Update order and insert outbox row
    Order-->>Queue: Enqueue order ID after commit
    Worker->>Queue: BRPOP order ID
    Worker->>DB: Lock order and find eligible riders
    Worker->>DB: Create 30-second dispatch offer
    Rider->>Order: Accept or decline offer
    Order->>DB: Lock order, rider, and offer
    Order->>DB: Assign rider and increment load
```

`DispatchOutbox` makes dispatch durable: if Redis enqueue fails after commit, the pending row remains in PostgreSQL and is replayed every five seconds. The recovery job re-publishes pending work.

Offer expiry, cancellation, and late acceptance are checked against database state inside the accept transaction. Strict ordered pessimistic locks on order, rider, and offer prevent deadlocks and double assignment. A database rider check constraint is the final capacity guard.

## Concurrency and Consistency

| Concern | Mechanism |
| --- | --- |
| Double order assignment | Order row lock plus assignment state check |
| Rider capacity overflow | Rider row lock plus capacity check and database constraint |
| Concurrent idempotent creation | Unique database key plus re-read in a new transaction |
| Offer timeout race | Transactional expiry check against `expires_at` |
| Dispatch after crash | Transactional outbox plus scheduled recovery |
| Payment replay | Unique `event_id` plus signed timestamp |
| Location scaling | Redis GEO and last-seen structures instead of JPA writes |
| SSE consistency | Events emitted after transaction commit |

## Live Tracking

`TrackingHub` maintains in-process SSE subscribers. On subscription it sends a complete order snapshot. Later events include status changes, payment success, assignment, rider location, ETA, and heartbeat updates. The `SseEmitter` may use `Authorization` or a query-string JWT for browser `EventSource` clients.

SSE is local to an application instance. Redis could be introduced as a pub/sub or durable event transport for multi-instance deployments.

## AI Support

Support requests are authorized for the caller's order. The AI service can call:

- `get_order_status`
- `get_rider_location_and_eta`
- `get_dispatch_history`
- `classify_delay_reason`

Tool inputs are resolved against live order, rider, location, and offer data. When Gemini is unavailable or `GEMINI_API_KEY` is absent, the service uses deterministic grounded tool execution instead of generating an unsupported status.

## Data Model

```mermaid
erDiagram
    USERS ||--o{ ORDERS : customer
    USERS ||--o{ ORDERS : restaurant
    USERS ||--o| RIDERS : rider-profile
    RIDERS ||--o{ DISPATCH_OFFERS : receives
    ORDERS ||--o{ DISPATCH_OFFERS : has
    ORDERS ||--o{ DISPATCH_OUTBOX : publishes
    ORDERS ||--o{ PAYMENT_EVENTS : records

    USERS {
        bigint id PK
        varchar email UK
        varchar password_hash
        varchar role
        double lat
        double lng
    }
    ORDERS {
        varchar id PK
        varchar customer_id
        varchar restaurant_id
        varchar rider_id
        varchar status
        varchar payment_status
        numeric total
        varchar idempotency_key UK
        double pickup_lat
        double pickup_lng
        double dropoff_lat
        double dropoff_lng
        bigint version
    }
    RIDERS {
        varchar rider_id PK
        int capacity
        int active_orders
        boolean online
        timestamp last_seen_at
    }
    DISPATCH_OFFERS {
        varchar id PK
        varchar order_id
        varchar rider_id
        varchar status
        timestamp expires_at
    }
```

Flyway migrations are in `src/main/resources/db/migration`. Schema validation is enabled in normal application mode.

## Scaling Path

The current module can scale vertically and with stateless replicas for most APIs. A production deployment should add:

1. Redis-backed SSE fan-out or a broker for cross-instance events.
2. Durable queue semantics and scheduled reclaiming instead of a Redis list used directly.
3. Distributed rate limiting backed by Redis for multi-instance enforcement.
4. Externalized payment, JWT, database, and AI secrets.
5. Observability for dispatch latency, offer expiry, outbox backlog, Redis latency, and webhook failures.
6. Read replicas or separate location telemetry ingestion if location volume grows beyond a single PostgreSQL and Redis deployment.

The modular package boundaries and location/queue interfaces make Redis, queue, and tracking implementations replaceable without rewriting domain controllers.
