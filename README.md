# Tomato Live — Order Dispatch & Live Tracking Backend

Tomato Live is a food delivery backend designed to handle
concurrent order dispatch, rider location tracking,
payment verification, and AI-powered customer support.

## Live Deployment

- API: https://tomato-live-jai.malaysiawest.cloudapp.azure.com
- Swagger UI: https://tomato-live-jai.malaysiawest.cloudapp.azure.com/docs
- OpenAPI specification: https://tomato-live-jai.malaysiawest.cloudapp.azure.com/v3/api-docs

## Technology Stack

| Component | Technology |
|---|---|
| Backend | Java 21, Spring Boot 3.3.5 |
| Database | PostgreSQL 16 |
| Location storage | Redis 7 GEO |
| Authentication | JWT, Spring Security |
| Database migrations | Flyway |
| Dispatch queue | PostgreSQL-backed asynchronous job queue |
| Live tracking | Server-Sent Events (SSE) |
| AI support | Groq API with tool calling |
| Testing | JUnit 5, Spring Boot integration tests |
| Load simulator | Python |
| Deployment | Docker Compose, Azure VM |
| HTTPS | Caddy reverse proxy |

## Features

| Requirement | Status |
|---|---|
| M1 — JWT authentication and role-based authorization | Implemented |
| M2 — Order state machine and idempotency | Implemented |
| M3 — Redis rider locations and offline detection | Implemented |
| M4 — Concurrent asynchronous order dispatch | Implemented |
| M5 — SSE live tracking and ETA | Implemented |
| M6 — Signed and idempotent payment webhooks | Implemented |
| M7 — Grounded AI order support and delay classification | Implemented |
| G1 — Dispatch concurrency integration tests | Implemented |
| G2 — Moving rider and order simulator | Implemented |
| Bonus — Redis-based rate limiting | Enabled |
| Bonus — Surge-aware dispatch | Implemented, disabled in live deployment pending verification |
| Bonus — Route-aware order batching | Not implemented |

## Architecture

The application is a modular monolith with separate modules
for authentication, orders, payments, riders, dispatch,
tracking, AI support, and rate limiting.

Dispatch is performed asynchronously by background workers,
rather than inside the order status HTTP request.

PostgreSQL is the source of truth for orders, payments,
rider capacity, offers, and dispatch jobs. Redis stores
high-frequency rider locations and rate-limit counters.

See [ARCHITECTURE.md](ARCHITECTURE.md) for the detailed design.

## Prerequisites

- Java 21
- Maven
- Docker and Docker Compose
- Python 3
- Groq API key for AI support

## Local Setup

### 1. Clone the repository

```bash
git clone https://github.com/OminusZeal/tomato-backend.git
cd tomato-backend
```

### 2. Configure environment variables

Copy `.env.example` to `.env`.

On Windows PowerShell:

```powershell
Copy-Item .env.example .env
```

On Linux:

```bash
cp .env.example .env
```

Set your database password, JWT secret, payment webhook
secret, and Groq API key in `.env`.

Never commit the actual `.env` file.

For evaluator-compatible testing, enable APP_EVAL_ENABLED
and configure the payment webhook secret specified in the
challenge contract.

### 3. Start PostgreSQL and Redis

```bash
docker compose up -d postgres redis
```

### 4. Start the backend

```bash
mvn spring-boot:run
```

The application will be available at:

- API: http://localhost:8080
- Swagger UI: http://localhost:8080/docs

Flyway automatically applies the database migrations
when the application starts.

## Authentication and Test Accounts

Tomato Live supports four JWT roles:

- CUSTOMER
- RESTAURANT
- RIDER
- ADMIN

Test authentication credentials are generated through
the evaluation actors endpoint instead of distributing
hard-coded usernames and passwords.

The endpoint must be enabled using APP_EVAL_ENABLED=true.

```http
POST /api/eval/actors
Content-Type: application/json
```

```json
{
  "riders": 2,
  "restaurants": 1,
  "customers": 1,
  "near": {
    "lat": 13.0827,
    "lng": 80.2707
  },
  "rider_capacity": 2
}
```

The response contains actor IDs, role-specific JWT tokens,
and rider capacity.

Use the returned token in subsequent requests:

```http
Authorization: Bearer <actor-token>
```

In Swagger UI, use the Authorize button to authenticate
as the required actor.

Admin tokens are operator-issued. Public admin registration
and public admin credentials are intentionally not provided.

## API Endpoints

| Method | Endpoint |
|---|---|
| POST | /api/eval/actors |
| POST | /api/orders |
| GET | /api/orders/:id |
| POST | /api/orders/:id/status |
| POST | /api/riders/:id/location |
| GET | /api/riders/:id/offers |
| POST | /api/riders/:id/offers/:offerId/accept |
| GET | /api/orders/:id/track |
| POST | /api/payments/webhook |
| POST | /api/support/ask |
| GET | /api/support/delays |
| GET | /api/dispatch/surge |

Refer to /docs for request and response schemas.

## Order Lifecycle

```text
PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED
```

Cancellation is subject to the state machine and
role-specific authorization rules.

An order cannot transition to ACCEPTED until
payment verification succeeds.

READY orders are submitted to the asynchronous
dispatch queue.

## Payment Webhook

The mock payment provider sends payment events to:

```http
POST /api/payments/webhook
```

Example event:

```json
{
  "id": "evt-example",
  "type": "payment.succeeded",
  "data": {
    "order_id": "<order-id>",
    "amount": 100
  }
}
```

The signature header follows the challenge contract:

```text
X-Signature: t=<unix-seconds>,v1=<hex-hmac>
```

The signature is calculated using HMAC-SHA256 over:

```text
<timestamp>.<raw-request-body>
```

Signature validation and payment-event idempotency
prevent unauthorized or repeated payment processing.

## Live Tracking

Customers can subscribe to:

```http
GET /api/orders/:id/track
Authorization: Bearer <customer-token>
Accept: text/event-stream
```

The SSE stream provides order status, rider location,
and estimated arrival information.

For example:

```bash
curl -N \
  -H "Authorization: Bearer <customer-token>" \
  -H "Accept: text/event-stream" \
  "http://localhost:8080/api/orders/<order-id>/track"
```

Only authorized users can access the order's tracking data.

## AI Support

The AI support endpoint is:

```http
POST /api/support/ask
```

It uses Groq with the configured openai/gpt-oss-20b model.

Order information is retrieved through backend tools
and actual order data rather than allowing the model
to invent order status.

Supported questions include:

- Where is my order?
- Why is my order late?

The backend verifies order ownership before retrieving data.
It also classifies delay reasons for operational monitoring.

A database-grounded fallback is available when the
external AI provider is unavailable.

## Redis Rate Limiting

Rate limiting uses atomic Redis Lua operations.

The configured default limits are:

| Endpoint | Limit per authenticated actor |
|---|---|
| Order creation | 600 requests/minute |
| Rider location updates | 120 requests/minute |
| AI support | 5 requests/minute |

Requests exceeding their limit receive HTTP 429.

## Integration Tests

Ensure the required local PostgreSQL and Redis test
services are running.

The integration tests use a separate test database.
Create tomato_test if it does not already exist:

```bash
docker compose exec postgres psql -U tomato -d postgres -c "CREATE DATABASE tomato_test;"
```

Run the complete Maven test suite:

```bash
mvn clean verify
```

Never run destructive integration tests against the
live production database.

The test suite covers:

- Order creation and idempotency
- Legal and illegal state transitions
- Payment signature validation
- Payment event idempotency
- Rider location and offline detection
- Dispatch concurrency and capacity
- SSE tracking
- AI delay classification and provider integration
- Redis rate limiting

## Load Simulator

Install simulator dependencies:

```bash
pip install -r simulator/requirements.txt
```

Run the simulator locally:

```bash
python simulator/simulator.py --base-url http://localhost:8080 --orders 300 --riders 100 --capacity 2 --workers 32 --timeout 120
```

To test the deployed API, replace localhost with the
public HTTPS hostname.

Configure the simulator with the same payment webhook secret
as the target deployment.

## Live Performance Benchmark

The following results were obtained against the live
Azure deployment on 27 December 2026.

Workload: 300 orders, 100 moving riders, rider capacity of 2.

| Metric | Result |
|---|---:|
| Created orders | 300/300 |
| Ready orders | 300/300 |
| Assigned within 120 seconds | 300/300 |
| Database-verified deliveries | 300/300 |
| Location pings | 1300 |
| Offer conflicts | 0 |
| Expired offers | 0 |
| Double assignments | 0 |
| Capacity violations | 0 |
| Inconsistent assignments | 0 |
| Average dispatch latency | 10.61 seconds |
| P95 dispatch latency | 33.80 seconds |
| Last observed assignment | 54.69 seconds |

All orders were assigned within the evaluation deadline
and successfully delivered.

These are project-run benchmark results, not official
judge results or a production-scale throughput guarantee.

## Production Deployment

The backend is deployed on an Azure Ubuntu virtual machine
with 2 vCPUs and 4 GB RAM.

Production services:

- Spring Boot backend
- PostgreSQL
- Redis
- Caddy HTTPS reverse proxy

The deployment uses:

- Dockerfile
- docker-compose.prod.yml
- Caddyfile
- A private .env.production file on the server

Start the production services:

```bash
sudo docker compose --env-file .env.production -f docker-compose.prod.yml up -d --build
```

Check container status:

```bash
sudo docker compose --env-file .env.production -f docker-compose.prod.yml ps
```

Database and Redis ports are not published publicly.
Only the HTTPS reverse proxy is intended for public API access.

## Known Limitations

- ETA is an approximation, not a road-network routing estimate.
- The live deployment uses a single virtual machine.
- Groq availability and free-tier limits affect AI response availability.
- Surge-aware prioritization is behind a feature flag and is
  disabled in the live deployment pending full verification.
- Route-aware batch optimization is not implemented.

## AI Usage Log

ChatGPT was used for architecture planning, implementation
guidance, code examples, integration test design, debugging,
deployment troubleshooting, and documentation assistance.

Groq is used as a runtime AI provider for customer support.

The project owner implemented the project, configured the
deployment, executed the integration tests and simulator,
and verified the live application.

## Author

Jai Surya V