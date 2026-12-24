# Tomato Live

Tomato Live is a Spring Boot backend for food delivery order orchestration. It combines role-based authentication, payment verification, asynchronous rider dispatch, live GPS tracking, SSE updates, and grounded AI support.

## Features

- JWT authentication for customers, restaurants, riders, and administrators
- Idempotent order creation and enforced order state transitions
- HMAC-SHA256 payment webhooks with timestamp replay protection
- Redis GEO rider locations and Redis-backed dispatch queues
- Transactional outbox with worker and scheduled recovery
- 30-second rider offers, timeout re-dispatch, batching, and surge-aware assignment
- SSE order snapshots and live ETA/location events
- Gemini function-calling support with deterministic grounded fallback
- Evaluation actor bootstrap and a 200-order/100-rider load simulator
- Docker Compose setup for PostgreSQL, Redis, and the application

For implementation and concurrency details, see [ARCHITECTURE.md](ARCHITECTURE.md).

## Tech Stack

| Area | Technology |
| --- | --- |
| Runtime | Java 17, Spring Boot 4.2 |
| API | Spring MVC, Spring Security, Bean Validation |
| Data | PostgreSQL 16, Spring Data JPA, Flyway |
| Location and queue | Redis 7, Lettuce GEO and LPUSH/BRPOP |
| Authentication | JJWT |
| Real-time delivery | Server-Sent Events |
| AI support | Gemini function calling with local fallback |
| Packaging | Maven, Docker multi-stage build |

## Quick Start

### Docker Compose

```bash
cp .env.example .env
# Set at least DB_PASSWORD, JWT_SECRET, and PAYMENT_WEBHOOK_SECRET in .env.
docker compose up --build
```

Endpoints:

- API: `http://localhost:8080`
- Swagger UI: `http://localhost:8080/docs`
- OpenAPI: `http://localhost:8080/openapi.json`
- Health: `http://localhost:8080/actuator/health`

Stop the stack:

```bash
docker compose down
```

Remove database and Redis volumes:

```bash
docker compose down -v
```

### Local Java Run

Requires Java 17, PostgreSQL, and optionally Redis.

```bash
export DB_URL='jdbc:postgresql://localhost:5432/your_db_name'
export DB_USERNAME='postgres'
export DB_PASSWORD='your-password'
export JWT_SECRET='base64-encoded-32-byte-secret'
export PAYMENT_WEBHOOK_SECRET='your-webhook-secret'
export TOMATO_REDIS_ENABLED=true
export REDIS_HOST=localhost
export REDIS_PORT=6379

./mvnw spring-boot:run
```

To run without Redis, set `TOMATO_REDIS_ENABLED=false`. The application then uses in-memory location and queue implementations.

## Configuration

Create `.env` from `.env.example` for Compose. `.env` is ignored by Git.

| Variable | Required | Purpose |
| --- | ---: | --- |
| `DB_URL` | Yes | PostgreSQL JDBC URL |
| `DB_USERNAME` | Yes | PostgreSQL user |
| `DB_PASSWORD` | Yes | PostgreSQL password |
| `JWT_SECRET` | Yes | Base64-encoded 256-bit HMAC key |
| `PAYMENT_WEBHOOK_SECRET` | Yes | HMAC secret for signed payment webhooks |
| `REDIS_URL` | No | Redis URL; supports `rediss://` TLS URLs |
| `REDIS_HOST` / `REDIS_PORT` | No | Redis host fallback; defaults to `localhost:6379` |
| `REDIS_USERNAME` / `REDIS_PASSWORD` | No | Redis authentication |
| `TOMATO_REDIS_ENABLED` | No | Enables Redis; defaults to `true` |
| `EVAL_ENABLED` | No | Enables `/api/eval/actors`; default `false` |
| `GEMINI_API_KEY` | No | Enables Gemini support; otherwise uses grounded fallback |
| `ADMIN_EMAIL` / `ADMIN_PASSWORD` | No | Creates an initial administrator |

Generate a JWT key:

```bash
openssl rand -base64 32
```

Additional dispatch, retry, location, rate-limit, and AI settings are documented in `.env.example`.

## API Overview

| Method | Path | Purpose |
| --- | --- | --- |
| `POST` | `/api/auth/register` | Register a customer |
| `POST` | `/api/auth/login` | Obtain a JWT |
| `POST` | `/api/orders` | Create an idempotent order |
| `GET` | `/api/orders/{id}` | Read an authorized order |
| `POST` | `/api/orders/{id}/status` | Apply an allowed status transition |
| `GET` | `/api/orders/{id}/track` | Subscribe to SSE tracking events |
| `POST` | `/api/riders/{id}/location` | Publish a rider GPS ping |
| `GET` | `/api/riders/{id}/offers` | List active dispatch offers |
| `POST` | `/api/riders/{id}/offers/{offerId}/accept` | Accept an offer |
| `POST` | `/api/riders/{id}/offers/{offerId}/decline` | Decline an offer |
| `POST` | `/api/payments/webhook` | Process a signed payment event |
| `POST` | `/api/support/ask` | Ask grounded support about an order |
| `GET` | `/api/admin/dashboard` | Read operational dashboard metrics |
| `POST` | `/api/eval/actors` | Bootstrap evaluation actors when enabled |

All protected endpoints require `Authorization: Bearer <jwt>`. Error responses use a common JSON shape:

```json
{
  "status": 409,
  "error": "Conflict",
  "message": "Illegal status transition",
  "timestamp": "2026-01-01T12:00:00Z"
}
```

## Order Lifecycle

```text
PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED
   \--------> CANCELLED
```

Payment must succeed before `PLACED` can become `ACCEPTED`. Ready orders enter asynchronous dispatch. Assigned riders can transition the order to `PICKED_UP` and `DELIVERED`.

## Testing

Run the self-contained test suite:

```bash
./mvnw test
```

Tests use H2 in PostgreSQL compatibility mode with in-memory Redis substitutes, so no external database or Redis service is required.

Run the Maven package build:

```bash
./mvnw clean package
```

## Load Simulation

Start the Docker stack with evaluation enabled:

```bash
EVAL_ENABLED=true docker compose up --build
```

Run the simulator:

```bash
python3 scripts/simulate.py \
  --url http://localhost:8080 \
  --orders 200 \
  --riders 100 \
  --capacity 2 \
  --webhook-secret "$PAYMENT_WEBHOOK_SECRET"
```

The simulator verifies that no order is assigned twice and no rider exceeds capacity.

## Security Notes

- Public registration always creates a `CUSTOMER`; privileged roles require administrative provisioning.
- Keep `.env`, JWT keys, payment secrets, database credentials, and Gemini credentials out of Git.
- Use HTTPS and a secret-backed payment webhook in production.
- The evaluation endpoint should remain disabled outside local or test environments.
- Actuator exposure is limited to health and info endpoints in the security configuration.

## Project Layout

```text
src/main/java/com/example/tomato_live/
├── auth/       Authentication, JWT, and security filter
├── common/     Shared exceptions and utilities
├── config/     Security, Redis, CORS, and bootstrap configuration
├── dispatch/   Offers, outbox, queue, and assignment workers
├── location/   Redis and in-memory location stores
├── order/      Order entity, API, state machine, and idempotency
├── payment/    Signed webhook processing and event deduplication
├── rider/      Rider profiles and location operations
├── support/    Grounded AI support
└── tracking/   SSE and ETA services
```
