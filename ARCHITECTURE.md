# Tomato Live — Architecture

## 1. System Overview

Tomato Live is a modular monolithic backend designed for
concurrent food order dispatch and live rider tracking.

The REST API, asynchronous dispatch worker, SSE gateway,
payment processor, and AI support module run in a single
Spring Boot deployment.

PostgreSQL provides transactional consistency and durable
storage. Redis provides efficient geospatial location
queries and distributed rate-limit counters.

## 2. Architecture Diagram

```mermaid
flowchart TD
    Customer["Customer"]
    Restaurant["Restaurant"]
    Rider["Rider"]
    Admin["Admin"]
    Payment["Mock Payment Provider"]

    Proxy["Caddy HTTPS Reverse Proxy"]
    Auth["Spring Security / JWT"]
    API["REST API"]

    Customer --> Proxy
    Restaurant --> Proxy
    Rider --> Proxy
    Admin --> Proxy
    Payment --> Proxy

    Proxy --> Auth
    Auth --> API

    API --> Orders["Order Service"]
    API --> Locations["Rider Location Service"]
    API --> Payments["Payment Service"]
    API --> Tracking["SSE Tracking Service"]
    API --> Support["AI Support Service"]
    API --> Limits["Rate Limiter"]

    Orders --> Queue["Durable Dispatch Queue"]
    Queue --> Worker["Background Dispatch Worker"]

    Worker --> Offers["Rider Offer Service"]
    Worker --> Locations

    Orders --> PG[("PostgreSQL")]
    Payments --> PG
    Offers --> PG
    Queue --> PG

    Locations --> Redis[("Redis GEO")]
    Limits --> Redis

    Tracking --> PG
    Tracking --> Redis
    Tracking --> Customer

    Support --> Tools["Support Tool Registry"]
    Tools --> PG
    Tools --> Tracking
    Support <--> Groq["Groq API"]
```

## 3. Data Model

PostgreSQL stores the durable business state.

| Entity | Responsibility |
|---|---|
| users | Actor identity and application role |
| orders | Order state, customer, restaurant, rider and monetary data |
| riders | Rider capacity and active order accounting |
| rider_offers | Dispatch offers, expiry time and offer status |
| dispatch_jobs | Pending dispatch work and worker leases |
| Payment event records | Webhook event deduplication and payment processing |
| dispatch_surge_zones | Demand and available-capacity snapshots for surge prioritization |

The database schema and constraints are defined by
Flyway migrations in src/main/resources/db/migration.

### Logical relationships

```mermaid
erDiagram
    USER ||--o{ ORDER : places
    RIDER ||--o{ OFFER : receives
    ORDER ||--o{ OFFER : has
    RIDER o|--o{ ORDER : assigned_to
    ORDER ||--o{ DISPATCH_JOB : dispatches
    ORDER ||--o{ PAYMENT_EVENT : records
```

This diagram represents logical relationships rather than
a complete physical schema.

### Redis data

Redis is used for:

- Rider geographic coordinates
- Rider presence and last-seen information
- Short-lived rate-limit counters
- Supporting realtime tracking and dispatch queries

Redis is not the authoritative source of order assignment
or payment state.

## 4. Order State Machine

```mermaid
stateDiagram-v2
    [*] --> PLACED
    PLACED --> ACCEPTED : Payment successful and restaurant accepts
    ACCEPTED --> READY : Restaurant marks food ready
    READY --> PICKED_UP : Assigned rider picks up
    PICKED_UP --> DELIVERED : Rider delivers
    DELIVERED --> [*]
```

Additional cancellation transitions are controlled
by the backend's explicit transition and authorization rules.

Illegal transitions are rejected.

The READY state triggers asynchronous dispatch.
A rider assignment does not itself advance the order
beyond READY; pickup is a separate operation.

Idempotency keys prevent duplicate order creation
when a client retries its request.

## 5. Asynchronous Dispatch Architecture

The HTTP request that transitions an order to READY
does not perform the full rider assignment process.

Instead, it creates dispatch work in PostgreSQL.

A scheduled background worker claims available jobs,
queries nearby riders, and offers orders to qualified riders.

```mermaid
sequenceDiagram
    participant R as Restaurant
    participant API as Order API
    participant DB as PostgreSQL Queue
    participant W as Dispatch Worker
    participant GEO as Redis GEO
    participant RIDER as Rider

    R->>API: Mark order READY
    API->>DB: Persist READY state and dispatch work
    API-->>R: Successful HTTP response

    W->>DB: Claim dispatch job
    W->>GEO: Find nearby online riders
    GEO-->>W: Distance-ranked candidates
    W->>DB: Validate eligibility and reserve offer
    RIDER->>API: GET rider offers
    RIDER->>API: Accept offer
    API->>DB: Validate and assign transactionally
    API-->>RIDER: Assignment result
```

## 6. Concurrency and Assignment Safety

### Problem

Multiple workers may attempt to dispatch the same order.
Multiple orders may also target the same rider concurrently.

A simple read-then-write implementation would be vulnerable
to race conditions.

### Solution

The backend uses PostgreSQL transactions, locking, and
conditional state checks around assignment operations.

Dispatch workers claim jobs using:

```sql
FOR UPDATE SKIP LOCKED
```

This allows workers to claim independent dispatch jobs
without processing the same locked queue row concurrently.

Job leases allow abandoned work to be recovered.

### Order assignment invariant

An order can have only one successful rider assignment.

Before assigning a rider, the backend verifies that:

1. The order is still eligible for dispatch.
2. The order has not already been assigned.
3. The offer is still valid.
4. The authenticated rider owns the offer.
5. The rider has sufficient remaining capacity.

These checks are performed within transactional
assignment operations so concurrent requests cannot
successfully bypass the invariants.

### Rider capacity invariant

A rider's active orders must never exceed the configured capacity.

Pending offers are taken into account when determining
whether a rider has available capacity.

The database is the authoritative source of capacity.
Redis location results are candidates, not authorization
to accept additional orders.

Completed or cancelled assignments release capacity
according to the order lifecycle rules.

## 7. Offer Expiry and Reassignment

Each rider offer is valid for 30 seconds.

If a rider does not accept before expiry:

1. The offer becomes invalid.
2. Reserved availability is released.
3. The order becomes eligible for another dispatch attempt.
4. The worker searches for the next eligible rider.

A late acceptance is rejected.

The acceptance operation checks the validity of the
offer transactionally rather than trusting the client clock.

Expired offers must not overwrite a newer assignment.

## 8. Rider Location Scaling

Riders submit location updates approximately every 5 seconds.

Storing every high-frequency position update as an
ordinary relational database write would add unnecessary
load to the main transactional database.

Redis GEO is used for:

- Updating the rider's latest coordinates.
- Finding riders near the restaurant.
- Ranking dispatch candidates by geographic distance.

Presence expiry is used to identify stale riders.

Riders that have not submitted a location update for
60 seconds are considered offline and excluded from
new dispatch selection.

This separates the high-frequency location write workload
from the durable order and payment workload.

## 9. Live Tracking and ETA

The tracking API uses Server-Sent Events.

SSE was chosen because order tracking primarily requires
one-way communication from the backend to the customer.

The stream reads current order state and rider location
and sends updated information to authorized subscribers.

Current configuration:

- Tracking polling interval: 2 seconds
- Heartbeat interval: 15 seconds
- Stream timeout: 5 minutes

Heartbeats help maintain the connection during periods
without meaningful tracking changes.

ETA is a distance-based approximation using the
latest available rider location and delivery destination.

It is recalculated as the rider moves.

ETA does not currently account for traffic congestion
or detailed road-network routing.

## 10. Payment Verification

Payment events are delivered through a mock provider webhook.

The backend validates the HMAC-SHA256 signature against
the original request body and timestamp.

Webhook event identifiers are used for idempotent processing.
A repeated payment event cannot apply the same payment twice.

Payment success is required before the restaurant
can accept the order.

Webhook verification is independent of normal user JWT
authentication because the caller is the payment provider.

## 11. AI Support Architecture

```mermaid
flowchart TD
    Q["Customer Question"] --> A["JWT and Order Ownership Check"]
    A --> S["Support Service"]
    S --> T["Support Tool Registry"]
    T --> D["Real Order and Tracking Data"]
    D --> S
    S <--> LLM["Groq Tool-Calling Model"]
    S --> F["Database-grounded Fallback"]
    S --> R["Customer Response"]
    F --> R
```

The AI model is not treated as a source of business state.

The support service retrieves authorized order
information through registered backend tools.

The Groq provider receives tool results and uses them
to answer customer questions.

A deterministic delay classifier supports operational
monitoring and fallback responses.

If the model is unavailable, the backend can return
a response grounded in actual database information.

## 12. Redis Rate Limiting

Rate limits are applied per authenticated actor and
endpoint category.

An atomic Redis Lua operation updates the request counter
and its expiry as a single Redis operation.

The fixed-window expiry prevents counters from
growing indefinitely.

Default limits:

- Order creation: 600 requests per minute
- Rider location ingestion: 120 requests per minute
- AI support: 5 requests per minute

Excess requests return HTTP 429 and retry information.

The selected limits preserve the expected rider location
ping frequency and avoid unnecessarily restricting
the evaluation simulator.

## 13. Surge-Aware Dispatch

Surge prioritization is implemented behind a feature flag.

The service calculates approximate geographic demand
based on waiting READY orders and nearby available
rider capacity.

A bounded surge factor influences the job claiming
priority rather than changing customer prices.

Jobs that have waited sufficiently long receive
starvation protection.

Surge does not replace the existing nearest-rider
selection or transaction-based assignment safeguards.

This feature remains disabled in the live deployment
pending complete surge-enabled load verification.

## 14. Deployment Architecture

```mermaid
flowchart TD
    Internet["Public Internet"]
    Azure["Azure Ubuntu VM"]

    Internet --> Caddy

    subgraph Azure
        Caddy["Caddy :80 / :443"]
        Backend["Spring Boot :8080"]
        Postgres[("PostgreSQL :5432")]
        Redis[("Redis :6379")]

        Caddy --> Backend
        Backend --> Postgres
        Backend --> Redis
    end

    Backend --> Groq["External Groq API"]
```

Deployment resources:

- Azure B2als_v2 virtual machine
- 2 vCPUs and 4 GB RAM
- Ubuntu 24.04 LTS
- Docker Compose
- Persistent Docker volumes
- Automatic container restart policies
- Caddy-managed HTTPS

The database and Redis are accessible only through
internal container networking.

Environment variables contain credentials and provider
configuration. Actual secrets are not committed to Git.

## 15. Engineering Trade-offs

| Decision | Benefit | Trade-off |
|---|---|---|
| Modular monolith | Simple deployment and transactional coordination | Shared deployment lifecycle |
| PostgreSQL dispatch queue | Durable jobs and transactional consistency | Polling adds database load |
| Redis GEO | Efficient location updates and nearest-neighbour queries | Redis outage affects location functionality |
| SSE | Simple server-to-client streaming | Persistent connections consume resources |
| Distance-based ETA | Fast and dependency-free | Less accurate than road-network routing |
| Single VM | Low cost and straightforward operations | No infrastructure high availability |
| Groq AI provider | Low hosting requirements for AI inference | External service and quota dependency |
| Fixed-window rate limiting | Simple and atomic enforcement | Requests may burst around window boundaries |

## 16. Load Test Results

Live Azure benchmark:

| Metric | Result |
|---|---:|
| Orders | 300 |
| Riders | 100 |
| Orders assigned within 120 seconds | 300 |
| Verified delivered | 300 |
| Double assignments | 0 |
| Capacity violations | 0 |
| Inconsistent assignments | 0 |
| Average dispatch latency | 10.61 seconds |
| P95 dispatch latency | 33.80 seconds |
| Last observed assignment | 54.69 seconds |

The benchmark validates the tested workload and
observed concurrency invariants.

It does not establish guaranteed production throughput
for every possible workload or failure scenario.

## 17. Future Improvements

- Multi-instance deployment with high availability.
- Route-aware delivery batching and optimization.
- Road-network and traffic-aware ETA.
- Distributed event streaming for larger SSE workloads.
- Automated database backups and observability.
- Full surge-enabled live load verification.