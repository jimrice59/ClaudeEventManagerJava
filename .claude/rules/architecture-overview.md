# Architecture Overview

## Three transports, one service layer

REST (`/api/v1/**`), the Thymeleaf web UI (`/ui/**`), and a gRPC server (port 9091 by default,
separate from the HTTP port 8080) all call the same `EventService`/`TicketService`/`VenueService`/
`PerformerService` beans — no business logic is duplicated across transports. The gRPC server now
covers the full CRUD surface for events/venues/performers plus every ticket transition, and has
its own auth layer (`JwtServerInterceptor`, validating the same custom JWT outside the servlet
filter chain below, since none of it sees gRPC traffic) with its own `ROLE_ADMIN` gate
(`GrpcCallSupport.runAdmin`, returning `PERMISSION_DENIED` — the gRPC equivalent of
`@PreAuthorize("hasRole('ADMIN')")`) for the same create/update/delete operations the REST API
restricts to admins — see grpc-api-server.md and docs/grpc-api-exposure.md. (Separately, ticket
purchases charge the MockPay payment service over REST, through a client generated from
`api-specs/mockpay/openapi.json`; see payment-service.md.)

`ArchitectureTest` (ArchUnit, part of `mvn test`) enforces this layering: transports never touch
`repository`/`cassandra` directly, and services never depend on a transport package.

## Request flow
```
HTTP Request
  → RateLimitFilter (highest precedence — runs before every filter chain below)
  │    Redis sliding-window check keyed by client IP; 429 short-circuits here,
  │    never reaching authentication/session/CSRF — see rate-limiting.md
  │
  → Filter chain @Order(1): OAuth2AuthorizationServerConfigurer
  │    matches /oauth2/**, /.well-known/** only
  │    (all other requests fall through to @Order(2) or higher)
  │
  → Filter chain @Order(2): form login
  │    matches /login only — used by authorization_code flow
  │
  → Filter chain @Order(3): Web UI (session-based)
  │    matches /ui/** only
  │    → Spring Security form login (/ui/login)
  │    → Session + CSRF enabled
  │    → WebEventController / WebVenueController / WebPerformerController / WebTicketController / WebAuthController
  │    → Same services as REST API
  │    → Thymeleaf template → HTML response
  │
  → Filter chain @Order(4): API (stateless)
       → JwtAuthenticationFilter (tries custom HS256 JWT first)
       → BearerTokenAuthenticationFilter (tries OAuth2 RS256 JWT if context not set)
       → SecurityFilterChain authorization rules
       → Controller (validates input with @Valid)
       → Service (business logic, Redis cache annotations)
       → Repository (JPA / PostgreSQL)
            ↓ (event, performer, ticket-operation, and sold-ticket insert/cancel delete, fire-and-forget)
       → CassandraAsyncWriter (@Async → cassandraExecutor thread pool → EventCassandraRepository / PerformerCassandraRepository / TicketOperationCassandraRepository)
            ↓ (performer video add/delete, fire-and-forget with retry)
       → PerformerVideoEventPublisher (@Async → kafkaExecutor thread pool → KafkaTemplate → performer-video-events topic)
```

## API endpoints

**OAuth2 / OIDC endpoints** (`/oauth2/**`, `/.well-known/**`, handled by the `@Order(1)` Authorization
Server filter chain) are Spring Authorization Server's standard set. Grant types are
`client_credentials`, `authorization_code` (via `/login`) and `refresh_token`. See
authentication-and-oauth2.md.

**Application endpoints** (handled by the `@Order(4)` API filter chain):

| Method | Path | Auth | Notes |
|---|---|---|---|
| POST | `/api/v1/auth/register` | public | returns custom JWT |
| POST | `/api/v1/auth/login` | public | returns custom JWT |
| GET | `/api/v1/events` | public | optional `?venueId=`, `?performerId=`, `?start=`, `?end=` (ISO datetime), **combined with AND**: any subset narrows the result, and `start`/`end` are inclusive and each works alone. Ordered by event date. 400 if `start` is after `end` or a value is malformed. Shared with gRPC `ListEvents` via `EventService.searchEvents(EventSearchCriteria)` |
| GET | `/api/v1/events/{id}` | public | cached |
| POST | `/api/v1/events` | ADMIN | 400 if `ticketsTotal` exceeds venue capacity; sets `status=AVAILABLE`; synchronously creates one AVAILABLE ticket per unit of `ticketsTotal` (Postgres only, not Cassandra); Cassandra dual-write of the event itself |
| PUT | `/api/v1/events/{id}` | ADMIN | body: `UpdateEventRequest` — unlike `POST`'s `EventRequest`, has no `ticketsTotal` field at all (fixed at creation, immutable); Cassandra dual-write |
| DELETE | `/api/v1/events/{id}` | ADMIN | sets `status=DELETING`; archives the event's **SOLD** tickets to Cassandra (AVAILABLE/RESERVED/PAYING tickets never had a completed sale and are skipped by the archive), then deletes **all** of the event's tickets from Postgres regardless of status (FK constraint); also deletes the event's `TicketOperation` rows from Postgres only (their Cassandra copies are left in place); deletes the event from Postgres only — its last-synced Cassandra copy is left in place |
| GET | `/api/v1/events/{id}/tickets/available` | public | paginated (`?page=&size=`, 0-based, size 1–100, default 0/20); tickets with status `AVAILABLE` and not currently held (reserved) in Redis, ordered by ticket id. Each ticket's `description` is `"<padded id> Open Seating"`, written at creation (see data-model) |
| POST | `/api/v1/events/{id}/tickets/reserve` | authenticated | reserves the **next** available ticket for the event (lowest id that is AVAILABLE in Postgres and not held) for the caller — same end state as `POST /api/v1/tickets/{id}/reserve`, a Redis hold that expires on its own. Redis `SET NX` decides each candidate, so concurrent calls get different tickets; it retries briefly if every candidate was grabbed concurrently. 404 if the event doesn't exist, 409 if no unheld AVAILABLE ticket exists, 503 if Redis is unavailable |
| GET | `/api/v1/events/{id}/tickets/available/count` | public | live count of tickets available to reserve: `AVAILABLE` in Postgres minus those currently held in Redis (`TicketRepository.countAvailableExcluding`) — not a stored counter; cached 5s |
| GET | `/api/v1/tickets/{id}` | public | checks Redis for a live hold first, then reads Postgres: while held, reports `RESERVED` with the holder's `userId` and `holdExpiresAt` (Postgres still says AVAILABLE); not cached (a cached answer would outlive the hold); 503 if Redis is unavailable; tickets have no external create/delete operation — see `POST /api/v1/events` and `DELETE /api/v1/events/{id}` above |
| GET | `/api/v1/tickets/me` | authenticated | paginated (`?page=&size=`, 0-based, size 1–100, default 0/20); every ticket the caller holds in Redis (reported `RESERVED`, with `holdExpiresAt`) or owns in Postgres (`PAYING`/`SOLD`), across all events, ordered by ticket id; the caller's own JWT `user_id` is the only one that can ever be queried — no way to look up another user's tickets |
| GET | `/api/v1/tickets/me/transactions` | authenticated | paginated (`?page=&size=`, default 0/20, size clamped to 100); the caller's ticket transactions (`TicketOperation` rows: PURCHASE, PAYMENT_DECLINED, CANCEL), newest first, as `TicketTransactionResponse`. Includes the event name and the ticket's `ticketDescription`; **never includes the payment `idempotencyToken`** (or `userId`). `operationDate` is an `OffsetDateTime`: the stored zone-less `LocalDateTime` is converted with the server's zone (the zone `LocalDateTime.now()` wrote it in; UTC in Docker), so clients can show it in the viewer's zone. Caveat: a row written by a JVM in a different zone (e.g. a local `mvn spring-boot:run` in PST against the same database) gets the wrong offset; storing `timestamptz`/`Instant` would remove that |
| POST | `/api/v1/tickets/{id}/reserve` | authenticated | requires current status AVAILABLE and no existing hold (else 400); places a Redis hold for the caller (from the JWT) that **expires on its own** after `ticket-reservation.hold-ttl` (default 2 minutes; docker compose sets 10); Postgres is not written; the response shows `RESERVED` and `holdExpiresAt`. Of concurrent reserves of one ticket, exactly one wins (Redis `SET NX`); 503 if Redis is unavailable |
| POST | `/api/v1/tickets/{id}/release` | authenticated | deletes the caller's hold; 400 if the ticket isn't held (or the hold already expired), 403 if someone else holds it |
| POST | `/api/v1/tickets/{id}/purchase` | authenticated | body: `{ paymentToken, paymentRequestId? }`; requires the ticket to be AVAILABLE in Postgres and held by the caller in Redis (no hold, e.g. expired → 400; another user's hold → 403; 409 if already PAYING); moves it to PAYING with `user_id` = caller, then deletes the hold; charges the ticket through the MockPay payment service (REST) — approved moves to SOLD and stamps `datePurchased`, declined moves back to AVAILABLE, a failed payment-service call (502) leaves the ticket PAYING — see payment-service.md and ticket-status-state-machine.md |
| POST | `/api/v1/tickets/{id}/cancel` | authenticated | requires current status SOLD and the caller's JWT `user_id` to match the ticket's; refunds the purchase in full through MockPay (`refund-<paymentId>` idempotency key, so a retry can't refund twice; a simulated purchase has nothing to refund), then moves back to AVAILABLE, clears `user_id`, and records a CANCEL `TicketOperation` carrying the refund id. Refund failure → 502, ticket stays SOLD (see data-model.md) |
| GET | `/api/v1/venues` | public | optional `?city=` |
| GET | `/api/v1/venues/{id}` | public | cached |
| POST | `/api/v1/venues` | ADMIN | |
| PUT | `/api/v1/venues/{id}` | ADMIN | |
| DELETE | `/api/v1/venues/{id}` | ADMIN | |
| GET | `/api/v1/performers` | public | optional `?name=` or `?genre=` |
| GET | `/api/v1/performers/{id}` | public | cached |
| POST | `/api/v1/performers` | ADMIN | Cassandra dual-write |
| PUT | `/api/v1/performers/{id}` | ADMIN | Cassandra dual-write |
| POST | `/api/v1/performers/{id}/videos` | ADMIN | add video URL; deduplicates shared URLs; Cassandra dual-write; Kafka event |
| DELETE | `/api/v1/performers/{id}/videos` | ADMIN | remove video URL from performer; Cassandra dual-write; Kafka event |
| DELETE | `/api/v1/performers/{id}` | ADMIN | Cassandra dual-write |
