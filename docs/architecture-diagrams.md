# Architecture diagrams

These diagrams show how the Event Manager works. They are written in
[Mermaid](https://mermaid.js.org/), which GitHub and most Markdown viewers (including VS Code
with a Mermaid extension) render as pictures. For the details behind each one, see
[design-document.md](design-document.md) and `.claude/rules/architecture-overview.md`.

1. [System context](#1-system-context): who talks to the app, and what the app talks to
2. [Inside the application](#2-inside-the-application): three transports, one service layer
3. [HTTP security filter chains](#3-http-security-filter-chains): how a request is routed and
   authenticated
4. [Ticket lifecycle](#4-ticket-lifecycle): the ticket state machine
5. [Reserve and purchase](#5-reserve-and-purchase-sequence): the main user flow, step by step
6. [Write paths](#6-write-paths-postgres-cache-cassandra-kafka): what happens to the data when
   something changes
7. [Docker Compose deployment](#7-docker-compose-deployment): containers and ports

## 1. System context

```mermaid
flowchart LR
    subgraph clients["Clients"]
        browser["Browser<br/>(Thymeleaf UI)"]
        react["React SPA<br/>(frontend/, Vite)"]
        api["API clients<br/>(curl, k6, OAuth2 apps)"]
        grpcc["gRPC clients<br/>(client/ module)"]
    end

    app["Event Manager<br/>Spring Boot 3.2 / Java 21<br/>HTTP :8080 · gRPC :9091"]

    subgraph data["Data and messaging"]
        pg[("PostgreSQL<br/>system of record")]
        redis[("Redis<br/>cache, holds,<br/>rate limits, payment ids")]
        cass[("Cassandra<br/>async copy + archive")]
        kafka[["Kafka<br/>performer-video-events"]]
    end

    pay["MockPay payment service<br/>(REST, :8000)"]
    prom["Prometheus → Grafana"]

    browser -- "HTML, session + CSRF<br/>/ui/**" --> app
    react -- "JSON + JWT<br/>/api/v1/**" --> app
    api -- "JSON + JWT<br/>/api/v1/**, /oauth2/**" --> app
    grpcc -- "protobuf + JWT<br/>:9091" --> app

    app --> pg
    app --> redis
    app -. "fire-and-forget" .-> cass
    app -. "fire-and-forget" .-> kafka
    app -- "charge ticket" --> pay
    prom -- "scrapes /actuator/prometheus" --> app
```

## 2. Inside the application

All three transports call the same service beans; no business logic is duplicated.
`ArchitectureTest` (ArchUnit) enforces that transports never touch repositories directly and
services never depend on a transport.

```mermaid
flowchart TB
    subgraph transports["Transports"]
        rest["REST controllers<br/>controller/*Controller"]
        web["Thymeleaf controllers<br/>web/Web*Controller"]
        grpc["gRPC services<br/>grpcserver/*GrpcServiceImpl<br/>+ JwtServerInterceptor"]
    end

    subgraph services["Service layer"]
        es["EventService"]
        ts["TicketService"]
        vs["VenueService"]
        ps["PerformerService"]
        as["AuthService"]
    end

    subgraph infra["Infrastructure"]
        repo["JPA repositories<br/>→ PostgreSQL"]
        cache["Spring Cache<br/>→ Redis (circuit breaker)"]
        holds["Reservation holds<br/>→ Redis"]
        cw["CassandraAsyncWriter<br/>@Async → Cassandra"]
        kp["PerformerVideoEventPublisher<br/>@Async + retry → Kafka"]
        pc["MockPay REST client<br/>(generated from OpenAPI)<br/>+ PaymentCacheService"]
    end

    rest --> services
    web --> services
    grpc --> services

    es --> repo & cache & cw
    ts --> repo & holds & pc & cw
    vs --> repo & cache
    ps --> repo & cache & cw & kp
    as --> repo
```

## 3. HTTP security filter chains

The rate limiter runs before everything else. Spring Security then picks the first filter chain
whose path matches. gRPC traffic doesn't pass through these filters; `JwtServerInterceptor`
validates the same JWT on port 9091.

```mermaid
flowchart TB
    req["HTTP request"] --> rl{"RateLimitFilter<br/>Redis sliding window<br/>per client IP"}
    rl -- "over limit" --> r429["429 + Retry-After"]
    rl -- "allowed" --> match{"Path?"}

    match -- "/oauth2/**, /.well-known/**" --> c1["Chain 1:<br/>OAuth2 Authorization Server<br/>(client_credentials, authorization_code,<br/>refresh_token)"]
    match -- "/login" --> c2["Chain 2:<br/>form login for authorization_code"]
    match -- "/ui/**" --> c3["Chain 3: Web UI<br/>session + CSRF, form login at /ui/login"]
    match -- "everything else<br/>(/api/v1/**, actuator, docs)" --> c4["Chain 4: API, stateless"]

    c4 --> jwt["JwtAuthenticationFilter<br/>custom HS256 JWT"]
    jwt --> bearer["BearerTokenAuthenticationFilter<br/>OAuth2 RS256 JWT, if not yet authenticated"]
    bearer --> authz{"Authorization rules<br/>+ @PreAuthorize"}
    authz -- "public GET, or authenticated,<br/>or ADMIN for writes" --> ctrl["REST controller<br/>@Valid input"]
    authz -- "no token" --> r401["401"]
    authz -- "wrong role" --> r403["403"]

    c3 --> wctrl["Web*Controller → Thymeleaf template"]
```

## 4. Ticket lifecycle

`RESERVED` exists only in Redis as a hold with a TTL; Postgres stores `AVAILABLE`, `PAYING` and
`SOLD`. There is no `CANCELLED` state: a cancelled ticket goes back to `AVAILABLE` and can be
sold again.

```mermaid
stateDiagram-v2
    [*] --> AVAILABLE: event created<br/>(one ticket per unit of ticketsTotal)

    AVAILABLE --> RESERVED: reserve<br/>(Redis SET NX hold for the caller)
    RESERVED --> AVAILABLE: release, or hold TTL expires

    RESERVED --> PAYING: purchase, Txn 1<br/>(row lock, userId = caller, hold deleted)
    PAYING --> SOLD: payment APPROVED, Txn 2<br/>(datePurchased, PURCHASE operation)
    PAYING --> AVAILABLE: payment DECLINED, Txn 2<br/>(userId cleared, PAYMENT_DECLINED operation)
    PAYING --> PAYING: payment call fails (502)<br/>ticket stays PAYING

    SOLD --> AVAILABLE: cancel by owner, after a MockPay refund<br/>(userId cleared, CANCEL operation with the refund id)
    SOLD --> SOLD: refund fails (502)

    note right of RESERVED
        Redis only.
        Postgres still says AVAILABLE.
    end note
```

## 5. Reserve and purchase sequence

The purchase is a saga: two short transactions with the payment call (up to 120 seconds) in
between, with no transaction open while it runs.

```mermaid
sequenceDiagram
    autonumber
    actor U as User
    participant C as TicketController
    participant S as TicketService
    participant R as Redis
    participant DB as PostgreSQL
    participant P as MockPay (REST)
    participant CA as Cassandra (async)

    U->>C: POST /api/v1/events/{id}/tickets/reserve (JWT)
    C->>S: reserveAvailableTicket(eventId, userId)
    S->>DB: lowest-id AVAILABLE tickets, excluding held ones
    S->>R: SET NX hold:{ticketId} = userId, TTL
    R-->>S: OK (or taken → try the next candidate)
    S-->>U: 200 RESERVED, holdExpiresAt

    U->>C: POST /api/v1/tickets/{id}/purchase {paymentToken}
    C->>S: purchaseTicket(id, token, requestId)
    rect rgb(235, 242, 255)
        note over S,DB: Txn 1: beginPayment
        S->>DB: SELECT ... FOR UPDATE
        S->>R: check the hold belongs to the caller
        S->>DB: status = PAYING, userId = caller
    end
    S->>R: delete the hold
    S->>P: POST /v1/payments (no transaction open)
    P-->>S: COMPLETED / FAILED / error
    rect rgb(235, 242, 255)
        note over S,DB: Txn 2: completePayment
        alt COMPLETED (APPROVED)
            S->>DB: status = SOLD, datePurchased, PURCHASE operation
        else FAILED or 400 (DECLINED)
            S->>DB: status = AVAILABLE, userId = null, PAYMENT_DECLINED operation
        end
    end
    S-)CA: after commit: ticket operation, and the sold ticket if approved (fire-and-forget)
    S-->>U: 200 SOLD, or 200 AVAILABLE if declined, or 502 if the call failed (stays PAYING)
```

## 6. Write paths: Postgres, cache, Cassandra, Kafka

Postgres is written synchronously and is the source of truth. The Redis cache is updated in the
same call. Cassandra and Kafka are written on background thread pools after the response, so
their failures never fail a request.

```mermaid
flowchart LR
    w["Admin write<br/>(create/update event or performer,<br/>add/remove a performer video)"] --> svc["Service method<br/>@Transactional"]
    svc -- "1. sync" --> pg[("PostgreSQL")]
    svc -- "2. @CachePut / @CacheEvict" --> rc[("Redis cache<br/>1h TTL; lists 30s–30min")]
    svc -- "3. @Async cassandraExecutor" --> cass[("Cassandra<br/>events, performers,<br/>ticket operations, sold-ticket archive")]
    svc -- "4. @Async kafkaExecutor<br/>RetryTemplate, 10 attempts" --> k[["Kafka topic<br/>performer-video-events<br/>key = performerId"]]
    k --> cons["PerformerVideoEventConsumer<br/>manual ack"]

    rd["Read by id"] --> cache{"In Redis cache?"}
    cache -- "hit" --> ret["return"]
    cache -- "miss, or Redis down<br/>(circuit breaker)" --> pg
```

## 7. Docker Compose deployment

`docker compose up -d` starts everything except Traefik, which needs `--profile traefik`. The
payment service (MockPay) isn't part of the compose stack; by default compose sets
`PAYMENT_SERVICE_ENABLED=false`, which approves every purchase with a simulated confirmation id.
With it set to `true`, the app calls MockPay on the host at `host.docker.internal:8000`.

```mermaid
flowchart TB
    user["Host / browser"]

    subgraph compose["docker compose network"]
        traefik["traefik<br/>:80, dashboard :9000<br/>(profile: traefik)"]
        app["app (event-manager:latest)<br/>:8080 HTTP, :9091 gRPC<br/>logs → ./logs/app.log"]
        pg[("postgres :5432")]
        redis[("redis :6379")]
        cass[("cassandra :9042")]
        cinit["cassandra-init<br/>(creates keyspace, exits)"]
        kafka[["kafka :9092 / kafka:29092<br/>KRaft, no ZooKeeper"]]
        prom["prometheus :9090"]
        graf["grafana :3000"]
    end

    user --> traefik --> app
    user --> app
    user --> graf
    app --> pg & redis & cass & kafka
    cinit --> cass
    prom -- "scrape" --> app
    graf --> prom
```
