# Event Manager — Design Document

This document describes the architecture, conventions, and design decisions behind the Event Manager
application: a Spring Boot backend (REST API, gRPC API, Thymeleaf web UI, and OpenAPI schema)
backed by PostgreSQL, Redis, Cassandra, and Kafka, charging tickets through the MockPay payment
service's REST API, with a standalone React frontend. It consolidates the same material that lives in
`.claude/rules/` (split there for Claude Code's per-file context loading) into one human-readable
reference.

For what changed recently, see [recent-changes.md](recent-changes.md).

## Table of Contents

- [Build & Run Commands](#build--run-commands)
  - [Docker](#docker)
- [Frontend](#frontend)
- [Architecture](#architecture)
  - [Request flow](#request-flow)
  - [API endpoints](#api-endpoints)
  - [OpenAPI schema](#openapi-schema)
  - [Connecting to PostgreSQL](#connecting-to-postgresql)
  - [Development test users](#development-test-users)
  - [Disabling authentication for development](#disabling-authentication-for-development)
  - [Authorization model](#authorization-model)
  - [Rate limiting](#rate-limiting)
  - [Thymeleaf web UI](#thymeleaf-web-ui)
  - [gRPC API server](#grpc-api-server)
  - [Exception handling](#exception-handling)
  - [Redis caching](#redis-caching)
  - [Data model relationships](#data-model-relationships)
  - [Ticket status state machine](#ticket-status-state-machine)
  - [Reservation holds (Redis)](#reservation-holds-redis)
  - [Payment service integration (MockPay REST client)](#payment-service-integration-mockpay-rest-client)
  - [Authentication flows](#authentication-flows)
  - [DTO separation](#dto-separation)
  - [Dependency injection](#dependency-injection)
  - [I/O model](#io-model)
  - [Transaction conventions](#transaction-conventions)
  - [Logging](#logging)
  - [Monitoring](#monitoring)
  - [Kubernetes](#kubernetes)
  - [OAuth 2.0 Authorization Server + Resource Server](#oauth-20-authorization-server--resource-server)
  - [Kafka messaging (performer video events)](#kafka-messaging-performer-video-events)
  - [Kafka consumer skeleton](#kafka-consumer-skeleton)
  - [Cassandra dual-write (events, performers, and ticket operations) and ticket backup](#cassandra-dual-write-events-performers-and-ticket-operations-and-ticket-backup)
  - [EventManagerClient](#eventmanagerclient)
  - [Test profile](#test-profile)
  - [Test classes](#test-classes)

## Build & Run Commands

**Java version requirement:** Lombok 1.18.32 is incompatible with Java 24. Always use Java 21.

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home
export MVN=/Users/jimrice1959/.sdkman/candidates/maven/current/bin/mvn
```

```bash
# App only — starts infrastructure + app container (port 8080); no Traefik
docker compose up -d

# After pulling or changing backend code: rebuild the app image. Plain `up -d` reuses an existing
# event-manager:latest image and does NOT rebuild it, so the container silently keeps running old
# code (e.g. a stale image still mapping a since-removed column fails every query that touches it).
# Only the app container is recreated; infrastructure containers and their data are untouched.
docker compose up -d --build app

# The app container also writes ./logs/app.log on the host (LOGGING_FILE_NAME, bind mount);
# `docker logs` still works. Size/history: APP_LOG_MAX_FILE_SIZE (10MB), APP_LOG_MAX_HISTORY (7);
# APP_LOG_FILE= (empty) turns it off.
tail -f logs/app.log

# App + Traefik — adds Traefik reverse proxy (port 80) and dashboard (port 9000)
docker compose --profile traefik up -d

# Compile — also runs protobuf-maven-plugin, generating gRPC stubs for this app's own gRPC server
# (src/main/proto/event_manager_api.proto, venue_api.proto, performer_api.proto), and
# openapi-generator-maven-plugin, generating the MockPay payment client from
# api-specs/mockpay/openapi.json. The first build on a
# machine needs network access: os-maven-plugin + protobuf-maven-plugin download a native
# protoc/protoc-gen-grpc-java binary from Maven Central for the host's OS/arch classifier.
JAVA_HOME=... $MVN compile

# Format Java sources (google-java-format via Spotless; run in client/ too). `spotless:check`
# runs in the `verify` phase (so `mvn verify`/`install` fail on unformatted code); `compile`,
# `test` and `package` don't check formatting.
JAVA_HOME=... $MVN spotless:apply

# Verify a change before committing: runs only the checks the changed files need (formatting,
# compile + Error Prone with zero warnings, affected tests + ArchitectureTest, client/, frontend
# lint/build, compose config, k6 inspect). --full runs everything; --live also rebuilds the app
# container and runs the k6 smoke test. Logs: .verify-logs/. The .githooks/pre-commit hook runs
# it too (enable per clone: git config core.hooksPath .githooks).
scripts/verify.sh [--full] [--live]

# Run application locally (against docker compose infrastructure only)
JAVA_HOME=... $MVN spring-boot:run

# Run all tests (requires H2; Redis/Postgres not needed for tests)
JAVA_HOME=... $MVN test

# Run a single test class
JAVA_HOME=... $MVN test -Dtest=VenueServiceTest
JAVA_HOME=... $MVN test -Dtest=EventServiceTest
JAVA_HOME=... $MVN test -Dtest=PerformerServiceTest

# Package jar
JAVA_HOME=... $MVN package -DskipTests

# Run packaged jar
java -jar target/event-manager-1.0.0.jar
```

### Docker

```bash
# Build image (~137 MB content size)
docker build -t event-manager .

# Run against the compose stack (dependencies on host)
docker run -p 8080:8080 -p 9091:9091 \
  -e DB_HOST=host.docker.internal \
  -e REDIS_HOST=host.docker.internal \
  -e CASSANDRA_HOST=host.docker.internal \
  -e KAFKA_BOOTSTRAP_SERVERS=host.docker.internal:9092 \
  event-manager
```

The Dockerfile is a two-stage build:
- **Build stage** (`maven:3.9-eclipse-temurin-21`): `pom.xml` and `.mvn/` (whose `jvm.config` carries the `jdk.compiler` flags Error Prone needs) are copied first and `dependency:go-offline` is run as a separate layer, so Maven dependencies are cached between builds and only re-downloaded when `pom.xml` changes. `dependency:go-offline` only pre-fetches declared `<dependencies>`, not plugin-execution artifacts — `protobuf-maven-plugin`'s native protoc/protoc-gen-grpc-java binaries are still fetched during the actual build step, so the image build needs network access even with a warm dependency cache.
- **Runtime stage** (`eclipse-temurin:21-jre-alpine`): copies only the packaged jar into a minimal Alpine JRE image. No JDK, no Maven, no source in the final image.

`.dockerignore` excludes `target/`, `.git/`, `.claude/`, `*.md`, and `dump.rdb`. `EXPOSE 8080 9091` covers both the REST API/web UI and this app's own gRPC server.

**Stale enum CHECK constraints on a long-lived Postgres volume.** There is no migration tool;
`ddl-auto: update` adds new columns but never rewrites an existing CHECK constraint. Hibernate
creates one per `@Enumerated(STRING)` column when a table is first created, so an enum value added
later fails with `violates check constraint "tickets_status_check"` (this happened with
`TicketStatus.PAYING` and `TicketOperationType.PAYMENT_DECLINED`/`PAYMENT_ERROR`). Compare the
constraints with the Java enums and widen the stale one:

```sql
SELECT conrelid::regclass, pg_get_constraintdef(oid) FROM pg_constraint WHERE contype = 'c';
ALTER TABLE tickets DROP CONSTRAINT tickets_status_check;
ALTER TABLE tickets ADD CONSTRAINT tickets_status_check
  CHECK (status IN ('AVAILABLE','RESERVED','PAYING','SOLD'));
```

Alternatively, `docker compose down -v` drops every volume so Hibernate recreates the schema. That
deletes all data, including registered users.

**Cassandra has the same blind spot.** `schema-action: create_if_not_exists` never alters a table,
so a field added to a Cassandra entity breaks every insert into that table. At startup,
`CassandraSchemaCheck` logs `Cassandra schema drift: ... run: ALTER TABLE ...` with the exact
statement to apply via `cqlsh`. See
[Cassandra dual-write](#cassandra-dual-write-events-performers-and-ticket-operations-and-ticket-backup).

All config values default to localhost with `postgres/postgres` credentials. Override via env vars: `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USERNAME`, `DB_PASSWORD`, `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD`, `CASSANDRA_HOST`, `CASSANDRA_PORT`, `CASSANDRA_KEYSPACE`, `CASSANDRA_DATACENTER`, `KAFKA_BOOTSTRAP_SERVERS`, `JWT_SECRET`, `JWT_EXPIRATION_MS`, `OAUTH2_ISSUER`, `TICKET_RESERVATION_MAX_RETRIES`, `TICKET_RESERVATION_HOLD_TTL`, `CASSANDRA_SCHEMA_CHECK_ENABLED`, `CASSANDRA_SCHEMA_CHECK_FAIL_ON_MISMATCH`, `REDIS_TIMEOUT`, `REDIS_CONNECT_TIMEOUT`, `REDIS_CIRCUIT_BREAKER_OPEN_DURATION`, `RATE_LIMIT_ENABLED`, `PAYMENT_SERVICE_ENABLED`, `PAYMENT_SERVICE_URL`, `PAYMENT_SERVICE_API_KEY`, `PAYMENT_SERVICE_CURRENCY`, `PAYMENT_SERVICE_DEADLINE`, `PAYMENT_SERVICE_CONNECT_TIMEOUT`, `GRPC_API_ENABLED`, `GRPC_API_PORT`, `SERVER_SSL_ENABLED`, `SERVER_SSL_KEY_STORE`, `SERVER_SSL_KEY_STORE_PASSWORD`, `SERVER_SSL_KEY_STORE_TYPE`, `SERVER_SSL_KEY_ALIAS`, `GRPC_API_TLS_ENABLED`, `GRPC_API_TLS_CERT_CHAIN_FILE`, `GRPC_API_TLS_PRIVATE_KEY_FILE`. There is no payment service in docker-compose. The MockPay client opens no connection until a purchase is attempted, so the app starts fine without one, and `docker-compose.yml` sets `PAYMENT_SERVICE_ENABLED` to `false` by default so purchases are simulated (always approved). `PAYMENT_SERVICE_ENABLED=true docker compose up -d app` charges through MockPay running on the host. `application.yml` defaults it to `true`, so `mvn spring-boot:run`, the packaged jar, and Kubernetes call the real payment service unless told otherwise — see [Payment service integration](#payment-service-integration-mockpay-rest-client). Both the REST API/web UI (HTTPS, via `server.ssl.*`) and this app's own gRPC server (`grpc-api.tls.*`) are plaintext by default; `certs/generate-dev-certs.sh` generates a matching self-signed cert for local TLS testing of both (see certs/README.md).

`docker compose up -d` also starts Prometheus (port 9090) and Grafana (port 3000, `admin`/`admin`). Prometheus scrapes `/actuator/prometheus` from both `app:8080` (docker-compose mode) and `host.docker.internal:8080` (local `mvn spring-boot:run` mode) — unreachable targets show as DOWN without affecting the other. Grafana is provisioned from `monitoring/grafana/`: the Prometheus data source and dashboards **4701** (JVM Micrometer) and **11378** (Spring Boot System Monitor) appear in an "Event Manager" folder on every start, with no manual setup.

**Traefik** is optional, activated via the `traefik` profile:

| Command | What starts | App access |
|---|---|---|
| `docker compose up -d` | Infrastructure + app | `http://localhost:8080` |
| `docker compose --profile traefik up -d` | Infrastructure + app + Traefik | `http://localhost` (port 80) or `http://localhost:8080` (direct) |

Traefik dashboard: `http://localhost:9000` (only when running with the `traefik` profile). Traefik auto-discovers the `app` container via Docker labels; `exposedbydefault=false` ensures only labeled services are routed. Scale with `docker compose --profile traefik up -d --scale app=3` — Traefik load-balances across all instances automatically.

## Frontend

`frontend/` is a standalone Vite + React 19 + TypeScript single-page app (routing via `react-router` v7 — import from `react-router`, not the legacy `react-router-dom` re-export package; lint via `oxlint`, whose React rules flag React 19 anti-patterns) that consumes the JSON REST API under `/api/v1/**`. It is independent of the server-rendered Thymeleaf UI under `/ui/**` (see [Thymeleaf web UI](#thymeleaf-web-ui)) — same backend, two separate frontends, no shared code.

```bash
cd frontend
npm install
npm run dev      # dev server on http://localhost:5173, proxies /api -> http://localhost:8080
npm run build     # tsc -b && vite build; output in frontend/dist
```

The backend must be running on port 8080 (`mvn spring-boot:run`, `docker compose up -d`, or the `dev` profile to skip auth) before `npm run dev` will return data — the frontend has no mock/offline mode.

**Structure:**

| Path | Purpose |
|---|---|
| `src/types.ts` | TypeScript interfaces mirroring every backend DTO 1:1 (`EventRequest` for create, `UpdateEventRequest` for edit — no `ticketsTotal`, `EventResponse` incl. `status: EventStatus`, `VenueDto`, `PerformerDto`, `TicketResponse`, `PerformerSummary`, `PurchaseTicketRequest`, `PagedResponse<T>`, `VideoRequest`, `AuthResponse`, etc.) |
| `src/api/client.ts` | Axios instance with an auth interceptor that attaches `Authorization: Bearer <token>` from `localStorage`; `extractErrorMessage()` unwraps the backend's error shapes (`ApiErrorBody`): `message` if present, else a `@Valid` failure's `errors` map joined as `field: message; …` |
| `src/api/{auth,events,performers,venues,tickets}.ts` | One thin wrapper function per backend endpoint — no business logic, just typed request/response. `tickets.ts` covers `getTicket`, `getAvailableTickets` (paginated, per event), `getMyTickets` (paginated, current user), `reserveTicket`/`reserveAvailableTicket` (by event)/`releaseTicket`/`purchaseTicket`/`cancelTicket` |
| `src/context/AuthContext.tsx` + `useAuth.ts` | `AuthContext.tsx` exports only the `AuthProvider` component (rendered as `<AuthContext value={…}>`, React 19 style) so Vite fast refresh works; the context object, its types, and the `useAuth()` hook (`use(AuthContext)`) live in `useAuth.ts`. Holds the logged-in user (`username`, `email`, `role`); persists token + user to `localStorage` (`event-manager.token`, `event-manager.user`) so a page refresh doesn't lose the session — there is no `GET /api/v1/auth/me` endpoint to re-fetch from. `localStorage` is shared by every window of the origin, so the provider listens for the `storage` event: a login as a different user in another window remounts the page tree as that user, and a logout elsewhere sends protected pages to `/login` (one user per browser profile). **Session limits:** an inactivity timeout of `VITE_IDLE_TIMEOUT_MINUTES` (default 15), counted across all windows via a shared `event-manager.lastActivity` key, with an `IdleWarning` "Still there?" countdown for the last minute; it also signs out once the JWT's `exp` passes, or on a 401 to a request that carried the current token. Automatic sign-outs show their reason on the login page. Client-side only, a convenience: the server-enforced limit is the JWT lifetime (30 minutes, no refresh token) |
| `src/components/NavBar.tsx` + `FoxMascot.tsx` + `TicketStack.tsx` | Site header on every page, branded **Foxy Ticket Service**: a dark-orange gradient band with the mascot (an original inline-SVG fox in three-quarter view with a happy, clever (not sly) expression: wide-open eyes looking at the viewer with a sparkle in each and cheeks lifting them into smiling eyes, upward-arched brows with one raised, and a confident open grin, on a deep-teal badge with a cream ring — teal, not cream, because the fox's snout is cream and washed out against a cream badge; `public/favicon.svg` is the same fox on a teal rounded-square tile for the same reason), the title in Fredoka (Google Fonts, linked in `index.html`; falls back to a system font offline), the tagline "Find a show. Grab a seat." followed by `TicketStack` (a decorative `aria-hidden` SVG of three fanned tickets in yellow, teal, and cream, with no text on them; semicircle side notches, a dashed tear-off perforation, and faint printed lines make them read as tickets), and the account links; below it, `NavLink` section tabs with an underlined active tab (on narrow screens the tab strip scrolls sideways, and `NavBar` scrolls the active tab into view after each navigation). The Events tab also counts as active on `/`, which renders the events list |
| `src/index.css` theme | Every color is a CSS token on `:root`, redefined under `prefers-color-scheme: dark`: cream page, white cards, deep-brown text, burnt-orange accent, `--on-accent` for text on accent buttons (white in light mode, dark in dark mode), `--text-muted` instead of an opacity hack, and `--success`/`--warning`/`--danger` sets. Status badges: AVAILABLE green, RESERVED orange, PAYING amber, SOLD dark. Text/accent pairs were chosen to stay at or above 4.5:1 contrast, and the header band's gradient stays in the darker oranges for that reason. Filter bars wrap instead of overflowing on phones (`min-width: 0` on fields, since a date input otherwise widens the page) |
| `src/components/TicketLabel.tsx` | "Ticket 00007 Open Seating": just "Ticket " + the ticket's `description`, which the backend writes at creation with the id already zero-padded to its event's width, so the frontend does no padding (falls back to "Ticket #7" if a ticket has no description). Used on the event page, My Tickets (including the checkout panel), and My Transactions (via the transaction's `ticketDescription`); `ticketLabelText` in `utils/format.ts` is the plain-text form used in messages. Rendered in tabular figures so the numbers line up |
| `src/pages/TransactionsPage.tsx` + `src/utils/format.ts` | **My Transactions** tab (`/transactions`, `RequireAuth`, tab shown only when logged in): the caller's purchases, declined payments, and cancellations from `getMyTransactions`, newest first, paginated. Each row: a colored type badge (Purchase green, Payment declined red, Cancellation amber), the event (linked) and its `TicketLabel`, the date in human form, the amount, and the confirmation code for purchases (truncated, full text on hover); a declined row's amount is struck through with "Not charged". `format.ts` holds the shared formatters, all via the browser's `Intl` APIs so output follows the viewer's locale and time zone: `formatDateTime` ("Wed, Nov 11, 2026, 2:39 PM"), `formatRelative` ("10 minutes ago", "yesterday"), and `formatMoney`. The idempotency token is never shown (the API doesn't send it) |
| `src/components/ProtectedRoute.tsx` | `AdminRoute` (`ROLE_ADMIN` only) and `RequireAuth` (any authenticated user, no role check) route guards, mirroring the backend's `@PreAuthorize` rules per endpoint — `AdminRoute` gates event/performer/venue create and edit routes, `RequireAuth` gates `/my-tickets`. Both redirect to `/login` with `state={{from: location}}` when unauthenticated, so `LoginPage` can send the user back after a successful login. **Client-side only** — a UX convenience, not a security boundary; the backend re-enforces every rule independently |
| `src/components/PurchasePanel.tsx` | Inline checkout inside a `RESERVED` row on `MyTicketsPage`. Shows the event's `ticketPrice` (fetched, since it's not on `TicketResponse`), takes a payment token, and generates **one** `paymentRequestId` per open panel, reused on every retry so a retry after a network error is idempotent. Outcomes: 200 + `SOLD` → approved; 200 + `AVAILABLE` → declined (the ticket was released); 502 → ticket stuck `PAYING` (no retry offered, since the backend 409s a purchase on a `PAYING` ticket); 400/409 → the ticket's state changed meanwhile; only a no-response error keeps the panel open for retry |
| `src/pages/*` | One component per screen: `LoginPage`, `RegisterPage`, `EventsPage` (filter bar with Venue, Performer, From and To; every filled-in field is sent together and ANDed by the backend; cards list each event's performers)/`EventDetailPage`/`EventFormPage` (create/edit share one form; `ticketsTotal` is `readOnly` in the form when editing since it's immutable, and only sent on create; `EventDetailPage` loads the event and the ticket info separately: the count and list both read Redis reservation holds, so when Redis is down the backend 503s them and the page still shows the event, with the backend's "reservations are temporarily unavailable" message in the tickets section, "—" for the count, and the reserve buttons hidden. Otherwise it shows the live available-ticket count via `getNumAvailableTickets`, a paginated list of `AVAILABLE` tickets, each labeled with its `TicketLabel` ("Ticket 00007 Open Seating", straight from the ticket's description), with a per-ticket Reserve button, and a "Reserve available ticket" button that lets the server pick one (hidden when the count is 0); both refresh the count and list after success *or* failure), `MyTicketsPage` (paginated list of the current user's own tickets across all events, each row led by its `TicketLabel`, with Purchase (via `PurchasePanel`)/Release for `RESERVED` tickets (under the badge, "Held until 2:23 PM (in 10 minutes)" from `holdExpiresAt`), Cancel for `SOLD` ones, and an explanation instead of actions for `PAYING` ones — the only screen that surfaces the full ticket lifecycle), `PerformersPage`/`PerformerDetailPage`/`PerformerFormPage` (video add/remove lives on the detail page, not the form), `VenuesPage`/`VenueFormPage` |

**Dev proxy vs. prod:** `vite.config.ts` proxies `/api/*` to `http://localhost:8080` in dev so no CORS configuration is needed locally. In production, set `VITE_API_BASE_URL` to the deployed backend origin (`src/api/client.ts` prepends it to `/api/v1`); if unset, requests go to the frontend's own origin, which only works behind a reverse proxy that forwards `/api` to the backend.

**Date handling:** `EventFormPage` reads/writes `<input type="datetime-local">`, which produces `yyyy-MM-ddTHH:mm` (no seconds). `EventRequest.eventDate` is built by appending `:00` before sending, matching `LocalDateTime` parsing on the backend. `EventsPage`'s From/To filters send the same seconds-less value as-is, which `EventController`'s `@DateTimeFormat(iso = DATE_TIME)` accepts (seconds are optional in ISO-8601 local date-times).

**Known lint warnings:** `oxlint`'s `react/set-state-in-effect` flags the fetch-on-mount pattern in 7 pages (`load()` called from a `useEffect` sets `loading`/`error` synchronously before awaiting). It works; removing it means a shared fetch hook or Suspense-based loading, a larger refactor that hasn't been done.

## Architecture

### Request flow

**Three transports, one service layer:** REST (`/api/v1/**`), the Thymeleaf web UI (`/ui/**`), and
this app's own gRPC server (port 9091 by default, separate from the HTTP port 8080) all call the
same `EventService`/`TicketService`/`VenueService`/`PerformerService` beans — no business logic is
duplicated across transports. The gRPC server has its own auth layer (`JwtServerInterceptor`,
validating the same custom JWT outside the servlet filter chain below) with its own `ROLE_ADMIN`
gate, mirroring the REST API's rules — see [gRPC API server](#grpc-api-server). (Separately, ticket
purchases charge the MockPay payment service over REST — see
[Payment service integration (MockPay REST client)](#payment-service-integration-mockpay-rest-client).) The diagram below covers the HTTP-based transports (REST and the web UI); gRPC
requests never pass through this filter chain at all.

```
HTTP Request
  → RateLimitFilter (highest precedence — runs before every filter chain below)
  │    Redis sliding-window check keyed by client IP; 429 short-circuits here,
  │    never reaching authentication/session/CSRF — see "Rate limiting" below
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

### API endpoints

**OAuth2 / OIDC endpoints** (handled by `@Order(1)` Authorization Server filter chain):

| Method | Path | Notes |
|---|---|---|
| GET | `/.well-known/openid-configuration` | OIDC discovery document |
| GET | `/.well-known/oauth-authorization-server` | OAuth2 server metadata |
| GET | `/oauth2/jwks` | Public key set (JWK Set) for token verification |
| POST | `/oauth2/token` | Issue access/refresh tokens (`client_credentials`, `authorization_code`, `refresh_token`) |
| GET | `/oauth2/authorize` | Start authorization_code flow (redirects to `/login`) |
| POST | `/oauth2/revoke` | Revoke a token |
| POST | `/oauth2/introspect` | Introspect a token |

**Application endpoints** (handled by the `@Order(4)` API filter chain):

| Method | Path | Auth | Notes |
|---|---|---|---|
| POST | `/api/v1/auth/register` | public | returns custom JWT |
| POST | `/api/v1/auth/login` | public | returns custom JWT |
| GET | `/api/v1/events` | public | optional `?venueId=`, `?performerId=`, `?start=`, `?end=` (ISO datetime), **combined with AND**: any subset narrows the result, and `start`/`end` are inclusive and each works alone. Ordered by event date. 400 if `start` is after `end` or a value is malformed. Shared with gRPC `ListEvents` via `EventService.searchEvents(EventSearchCriteria)` |
| GET | `/api/v1/events/{id}` | public | cached |
| POST | `/api/v1/events` | ADMIN | 400 if `ticketsTotal` exceeds venue capacity; sets `status=AVAILABLE`; synchronously creates one AVAILABLE ticket per unit of `ticketsTotal` (Postgres only, not Cassandra); Cassandra dual-write of the event itself |
| PUT | `/api/v1/events/{id}` | ADMIN | body: `UpdateEventRequest` — unlike `POST`'s `EventRequest`, it has no `ticketsTotal` field at all (fixed at creation, immutable); Cassandra dual-write |
| DELETE | `/api/v1/events/{id}` | ADMIN | sets `status=DELETING`; archives the event's **SOLD** tickets to Cassandra (AVAILABLE/RESERVED/PAYING tickets never had a completed sale and are skipped by the archive), then deletes **all** of the event's tickets from Postgres regardless of status (every ticket must be gone before the event row can be removed, FK constraint); also deletes the event's `TicketOperation` rows from Postgres only (their Cassandra copies are left in place); deletes the event from Postgres only — its last-synced Cassandra copy is left in place |
| GET | `/api/v1/events/{id}/tickets/available` | public | paginated (`?page=&size=`, 0-based, size 1–100, default 0/20); tickets with status `AVAILABLE` and not currently held (reserved) in Redis, ordered by ticket id. Each ticket's `description` is `"<padded id> Open Seating"`, written at creation (see data-model) |
| POST | `/api/v1/events/{id}/tickets/reserve` | authenticated | reserves the **next** available ticket for the event (lowest id that is AVAILABLE in Postgres and not held) for the caller — same end state as `POST /api/v1/tickets/{id}/reserve`, a Redis hold that expires on its own. Redis `SET NX` decides each candidate, so concurrent calls get different tickets; it retries briefly if every candidate was grabbed concurrently. 404 if the event doesn't exist, 409 if no unheld AVAILABLE ticket exists, 503 if Redis is unavailable |
| GET | `/api/v1/events/{id}/tickets/available/count` | public | live count of tickets available to reserve: `AVAILABLE` in Postgres minus those currently held in Redis (`TicketRepository.countAvailableExcluding`) — not a stored counter; cached 5s |
| GET | `/api/v1/tickets/{id}` | public | checks Redis for a live hold first, then reads Postgres: while held, reports `RESERVED` with the holder's `userId` and `holdExpiresAt` (Postgres still says AVAILABLE); not cached (a cached answer would outlive the hold); 503 if Redis is unavailable; tickets have no external create/delete operation — see `POST /api/v1/events` and `DELETE /api/v1/events/{id}` above |
| GET | `/api/v1/tickets/me` | authenticated | paginated (`?page=&size=`, 0-based, size 1–100, default 0/20); every ticket the caller holds in Redis (reported `RESERVED`, with `holdExpiresAt`) or owns in Postgres (`PAYING`/`SOLD`), across all events, ordered by ticket id; the caller's own JWT `user_id` is the only one that can ever be queried — no way to look up another user's tickets |
| GET | `/api/v1/tickets/me/transactions` | authenticated | paginated (`?page=&size=`, default 0/20, size clamped to 100); the caller's ticket transactions (`TicketOperation` rows: PURCHASE, PAYMENT_DECLINED, CANCEL), newest first, as `TicketTransactionResponse`. Includes the event name and the ticket's `ticketDescription`; **never includes the payment `idempotencyToken`** (or `userId`). `operationDate` is an `OffsetDateTime`: the stored zone-less `LocalDateTime` is converted with the server's zone (the zone `LocalDateTime.now()` wrote it in; UTC in Docker), so clients can show it in the viewer's zone. Caveat: a row written by a JVM in a different zone (e.g. a local `mvn spring-boot:run` in PST against the same database) gets the wrong offset; storing `timestamptz`/`Instant` would remove that |
| POST | `/api/v1/tickets/{id}/reserve` | authenticated | requires current status AVAILABLE and no existing hold (else 400); places a Redis hold for the caller (from the JWT) that **expires on its own** after `ticket-reservation.hold-ttl` (default 2 minutes; docker compose sets 10); Postgres is not written; the response shows `RESERVED` and `holdExpiresAt`. Of concurrent reserves of one ticket, exactly one wins (Redis `SET NX`); 503 if Redis is unavailable |
| POST | `/api/v1/tickets/{id}/release` | authenticated | deletes the caller's hold; 400 if the ticket isn't held (or the hold already expired), 403 if someone else holds it |
| POST | `/api/v1/tickets/{id}/purchase` | authenticated | body: `{ paymentToken, paymentRequestId? }`; requires the ticket to be AVAILABLE in Postgres and held by the caller in Redis (no hold, e.g. expired → 400; another user's hold → 403; 409 if already PAYING); moves it to PAYING with `user_id` = caller, then deletes the hold; charges the ticket through the MockPay payment service (see [Payment service integration (MockPay REST client)](#payment-service-integration-mockpay-rest-client)) — approved moves to SOLD and stamps `datePurchased`, declined moves back to AVAILABLE, and a failed payment-service call (502) leaves the ticket PAYING (nothing reconciles it automatically yet). Row-locked: of concurrent purchases of one ticket, exactly one reaches the payment service and the rest get 409 |
| POST | `/api/v1/tickets/{id}/cancel` | authenticated | requires current status SOLD and the caller's JWT `user_id` to match the ticket's; refunds the purchase in full through MockPay (`refund-<paymentId>` idempotency key, so a retry can't refund twice; a simulated purchase has nothing to refund), then moves back to AVAILABLE, clears `user_id`, and records a CANCEL `TicketOperation` carrying the refund id. Refund failure → 502, ticket stays SOLD (see **Data model relationships**) |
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

### OpenAPI schema

`springdoc-openapi-starter-webmvc-ui:2.5.0` is on the classpath. It scans all `@RestController` classes at startup and auto-generates an OpenAPI 3.0 schema. No code generation step is needed — the schema is produced at runtime from the live application.

**Endpoints (no auth required):**

| URL | Format | Notes |
|---|---|---|
| `http://localhost:8080/v3/api-docs` | JSON | Full OpenAPI 3.0 schema |
| `http://localhost:8080/v3/api-docs.yaml` | YAML | Same schema in YAML format |
| `http://localhost:8080/swagger-ui.html` | HTML | Interactive Swagger UI; supports "Try it out" |

Both `/v3/api-docs/**` and `/swagger-ui/**` are explicitly permitted in `SecurityConfig` so they are accessible without a token.

**What the schema captures automatically** (from Spring MVC metadata):
- All routes, HTTP methods, path parameters, and query parameters
- Request body shapes (from `@RequestBody` DTOs)
- Response body shapes (from declared return types)
- Bean validation constraints (`@NotBlank`, `@Min`, `@DecimalMax`, etc.) translated to JSON Schema keywords

**What the manual annotations add** (beyond what springdoc can infer):
- `@Tag` on each controller — groups endpoints into named sections in Swagger UI (Authentication, Events, Venues, Performers)
- `@Operation(summary, description)` on each method — human-readable summary line and longer description including auth requirements and business rules (e.g. ticket count limits, deduplication behaviour for video URLs)
- `@SecurityRequirement(name = "bearerAuth")` on write/admin endpoints — renders the lock icon in Swagger UI and wires to the `bearerAuth` scheme
- `@ApiResponse` per status code — documents 400/401/403/404 error cases and what triggers them (e.g. "Would exceed venue capacity" for 400 on release tickets)
- `@Parameter(description)` on path variables and query params — clarifies filter semantics (e.g. that `?name=` is a case-insensitive substring match while `?genre=` is an exact match)
- `@Schema(description, example)` on every DTO field — populates the "Example Value" panel and "Try it out" form with realistic data

**Security scheme:** `OpenApiConfig` registers a single `bearerAuth` HTTP Bearer JWT scheme. Clicking the **Authorize** button in Swagger UI and pasting a JWT from `POST /api/v1/auth/login` adds `Authorization: Bearer <token>` to all subsequent "Try it out" requests automatically.

**Downloading the schema** for use with code generators or API clients:
```bash
# JSON
curl http://localhost:8080/v3/api-docs -o openapi.json

# YAML
curl http://localhost:8080/v3/api-docs.yaml -o openapi.yaml
```

### Connecting to PostgreSQL

**Via Docker (always works, no local psql required):**

```bash
docker exec -it eventmanager-postgres psql -U postgres -d eventdb
```

**From the host with a local psql install:**

```bash
psql -h localhost -p 5432 -U postgres -d eventdb
```

If this connects to a local PostgreSQL instead of the Docker container (error: `role "postgres" does not exist`), another process is already bound to port 5432. Check with `lsof -i :5432`. Stop the local instance first:

```bash
brew services stop postgresql@16   # adjust version as needed
```

**Useful psql commands once connected:**

```sql
\dt                          -- list tables
\d users                     -- describe the users table
SELECT * FROM users;
SELECT * FROM events;
SELECT * FROM venues;
SELECT * FROM performers;
\q                           -- quit
```

### Development test users

The `POST /api/v1/auth/register` endpoint always creates users as `ROLE_USER`. There is no API path to create an admin — the role must be updated directly in the database after registration.

**Create both users via the register endpoint:**

```bash
# Regular user
curl -X POST http://localhost:8080/api/v1/auth/register \
  -H "Content-Type: application/json" \
  -d '{"username":"user1","email":"user1@example.com","password":"password123"}'

# Admin (registers as ROLE_USER; promoted in the next step)
curl -X POST http://localhost:8080/api/v1/auth/register \
  -H "Content-Type: application/json" \
  -d '{"username":"admin","email":"admin@example.com","password":"password123"}'
```

**Promote the admin user:**

```bash
docker exec -it eventmanager-postgres psql -U postgres -d eventdb
```

```sql
UPDATE users SET role = 'ROLE_ADMIN' WHERE username = 'admin';

-- verify
SELECT id, username, email, role, created_at FROM users;
```

Passwords are BCrypt-encoded by the app. Inserting rows directly via SQL would require pre-computing a BCrypt hash; using the register endpoint and then flipping the role column is the correct approach.

**Login and use the token:**

```bash
# Login and capture token
TOKEN=$(curl -s -X POST http://localhost:8080/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{"username":"admin","password":"password123"}' | jq -r '.token')

# Use token in subsequent requests
curl -H "Authorization: Bearer $TOKEN" http://localhost:8080/api/v1/events
```

### Disabling authentication for development

`DevSecurityConfig` (`com.eventmanager.config`, `@Profile("dev")`) defines a single `@Order(0)` filter chain that matches `/**` and calls `permitAll()` with CSRF disabled. Because `@Order(0)` is lower than all production chains (orders 1–4), it intercepts every request before any auth logic runs. The production `SecurityConfig` and `AuthorizationServerConfig` beans still load — they just never see any traffic.

Activate with any of:

```bash
# Maven
JAVA_HOME=... $MVN spring-boot:run -Dspring-boot.run.profiles=dev

# Packaged jar
java -Dspring.profiles.active=dev -jar target/event-manager-1.0.0.jar

# Environment variable (shell or docker compose)
SPRING_PROFILES_ACTIVE=dev
```

`application-dev.yml` is also loaded when the profile is active. It enables SQL logging (`spring.jpa.show-sql: true`) and sets `DEBUG` level for `com.eventmanager` and `org.springframework.security`. To re-enable authentication, remove the profile flag — no code changes needed.

### Authorization model
Defined in `SecurityConfig.securityFilterChain` (`@Order(4)`; bypassed when the `dev` profile is active):
- Public (no token): `GET /api/v1/events/**`, `GET /api/v1/venues/**`, `GET /api/v1/performers/**`, `GET /api/v1/tickets/**` (except `/me`, see below), `POST /api/v1/auth/**`, `/actuator/health`, `/actuator/prometheus`
- Authenticated (`ROLE_USER` or `ROLE_ADMIN`): `GET /api/v1/tickets/me`, `GET /api/v1/tickets/me/transactions`, `POST /api/v1/events/{id}/tickets/reserve`, `POST /api/v1/tickets/{id}/reserve`, `POST /api/v1/tickets/{id}/release`, `POST /api/v1/tickets/{id}/purchase`, `POST /api/v1/tickets/{id}/cancel` (any authenticated user — not ADMIN-only; see **Tickets** ticket ownership below)
- Admin only (`ROLE_ADMIN`): `POST/PUT/DELETE /api/v1/events/**` (create, update, delete — except `POST /api/v1/events/{id}/tickets/reserve`, above), `POST/PUT/DELETE /api/v1/venues/**`, `POST/PUT/DELETE /api/v1/performers/**` (includes video sub-routes), `/api/v1/admin/**`

Tickets have no external create or delete route: they're created synchronously as a side effect of `POST /api/v1/events` (one AVAILABLE ticket per unit of `ticketsTotal`, which `createEvent` validates is `<= venue.capacity` before saving) and removed as a side effect of `DELETE /api/v1/events/{id}` (backed up to Cassandra, then deleted). There is also no generic "set status" route: `TicketController` exposes `GET /api/v1/tickets/{id}` (public), `GET /api/v1/tickets/me` (authenticated), and one dedicated endpoint per valid transition — `POST /{id}/reserve`, `POST /{id}/release`, `POST /{id}/purchase`, `POST /{id}/cancel` — each any authenticated user, with ownership rules enforced in `TicketService` rather than by role — see the `Ticket.userId` note under **Data model relationships**. This was changed from ADMIN-only once ticket reservation needed to be a self-service action any user can perform on their own behalf — there's no separate ADMIN override; every authenticated user hits the same rules. The one event-level ticket operation is `POST /api/v1/events/{id}/tickets/reserve`, which still reserves a single individual ticket (one the server picks), not a counter; there is no event-level release. `ticketsTotal` is a fixed capacity, not a live counter, and per-ticket status is the only state that reserve/release/purchase/cancel change; the closest read is `EventService.getNumAvailableTickets`/`GET /api/v1/events/{id}/tickets/available/count`, a public, unauthenticated query.

The filter chain's own rule for `/api/v1/events/**` only requires *authentication* (`.anyRequest().authenticated()`), but every write under that prefix (`POST`/`PUT`/`DELETE`) is further narrowed to ADMIN by `@PreAuthorize` — except `POST /api/v1/events/{id}/tickets/reserve`, the one authenticated-but-not-admin action under that prefix. The role split is enforced by `@PreAuthorize` on each controller method (`hasRole('ADMIN')` on `EventController.createEvent`/`updateEvent`/`deleteEvent`; `isAuthenticated()` on `EventController.reserveAvailableTicket` and `TicketController.getMyTickets`/`reserveTicket`/`releaseTicket`/`purchaseTicket`/`cancelTicket`). Fine-grained rules use `@PreAuthorize` on controller methods; the filter chain rules are the outer gate. `GET /api/v1/tickets/**` is a special case worth calling out: the filter-chain rule `.requestMatchers(HttpMethod.GET, "/api/v1/tickets/**").permitAll()` exists for `getTicketById`, which really is public — but Spring evaluates `authorizeHttpRequests` matchers in declared order and takes the first match, so a *more specific* `.requestMatchers(HttpMethod.GET, "/api/v1/tickets/me", "/api/v1/tickets/me/**").authenticated()` is declared immediately before it. The `/me/**` pattern matters: when `/me/transactions` was added, a matcher for exactly `/me` would have let it fall through to the broad `permitAll`, and an anonymous request got 403 instead of 401 (caught by `TicketControllerTest`, mutation-checked). Without that, an anonymous request to `/me` would fall through the broad `permitAll` at the filter layer and only get rejected by `@PreAuthorize("isAuthenticated()")` at the method-security layer — which throws a plain `AccessDeniedException` (403), not the `AuthenticationException` that triggers `BearerTokenAuthenticationEntryPoint` (401), breaking the 401-vs-403 convention described below for this one path.

Unauthenticated requests to protected endpoints return **401** — `oauth2ResourceServer` installs a `BearerTokenAuthenticationEntryPoint`. Authenticated-but-insufficient-role requests return **403** (from `GlobalExceptionHandler.handleAccessDeniedException`).

### Rate limiting
`RateLimitFilter` (`com.eventmanager.ratelimit`) enforces a global, Redis-backed rolling-window rate limit
across the whole app — both `/api/v1/**` and `/ui/**` — keyed by client IP (`X-Forwarded-For` if present,
falling back to the raw socket address), regardless of authentication state. It is registered by
`RateLimitConfig` as a plain `FilterRegistrationBean` (not a `@Component` on the filter class itself, which
would cause Spring Boot to auto-register it a second time) with `Ordered.HIGHEST_PRECEDENCE`, so it runs before
every Spring Security filter chain — a rejected request never reaches authentication, session, or CSRF handling.
`/actuator/**` is exempted unconditionally so Prometheus scraping and the Kubernetes liveness/readiness probes
are never throttled.

**Algorithm — sliding window, not a fixed bucket:** `RateLimiter` records each accepted request as a member of a
Redis sorted set (ZSET) scored by its timestamp in epoch millis, under key `rate-limit:ip:<address>`. A single
Lua script (`EVAL`, so the prune → count → conditionally-add sequence is atomic and race-free across concurrent
requests on the same key) removes members older than the current window before counting what's left:

```lua
redis.call('ZREMRANGEBYSCORE', key, '-inf', now - window)
local count = redis.call('ZCARD', key)
if count < limit then
    redis.call('ZADD', key, now, member)
    redis.call('PEXPIRE', key, window)
    return 1
end
redis.call('PEXPIRE', key, window)
return 0
```

This is a true rolling window: a fixed-window counter (`INCR` + `EXPIRE` on a clock-aligned bucket) would let a
client burst up to 2x the limit by timing requests around the reset boundary, which is exactly the burst
behavior a rate limiter is meant to prevent. The key's TTL is (re)set to the window length on every call — "TTL
per time window" — so a key that goes idle for a full window expires and cleans itself up with no separate
eviction job.

**Configuration** (`RateLimitProperties`, bound from `rate-limit.*`): `enabled` (`RATE_LIMIT_ENABLED`, default
`true`), `window-duration` (`RATE_LIMIT_WINDOW_DURATION`, a Spring `Duration` in simple format like `1s`/`500ms`,
default `1s`), `max-requests` (`RATE_LIMIT_MAX_REQUESTS`, default `1000`) — i.e. 1000 requests per rolling
1-second window out of the box, generous enough to absorb legitimate bursts while still bounding runaway/abusive
traffic. Disabled entirely in the `test` profile (`application-test.yml`) since no Redis broker runs there and
`@AutoConfigureMockMvc` would otherwise route every `MockMvc` request through this filter.

**Failure mode:** `RateLimiter.isAllowed` catches any exception from the Redis call and fails open (returns
`true`), logging a `WARN`. The script call goes through the shared `RedisCircuitBreaker` (see
[Redis caching](#redis-caching)): after one Redis connection failure or timeout, `isAllowed` returns `true` for
the next `redis.circuit-breaker.open-duration` (5s) without calling Redis, instead of every request first
waiting out the 2s Redis timeout. A rate limiter's own datastore being unreachable should never itself take the whole
API down — that would turn a transient Redis blip into a hard outage for every client, which is a worse outcome
than temporarily not rate-limiting at all.

**Response on rejection:** `429 Too Many Requests` with a `Retry-After` header (the window length, in seconds)
and a JSON body matching `GlobalExceptionHandler.ErrorResponse`'s shape (`{"status":429,"message":"..."}`,
constructed by hand here since this filter runs ahead of Spring MVC/`GlobalExceptionHandler` entirely).

### Thymeleaf web UI

`spring-boot-starter-thymeleaf` and `thymeleaf-extras-springsecurity6` are on the classpath. All UI pages are served under `/ui/**` by a dedicated set of `@Controller` classes in `com.eventmanager.web`. The REST API under `/api/v1/**` is entirely unchanged.

**Authentication for the web UI** is session-based and completely separate from the JWT-based REST API. When a user POSTs to `POST /ui/login`, Spring Security validates credentials against the same `UserDetailsServiceImpl` / user table, creates an `HttpSession`, and redirects to `/ui/events`. The session cookie is used for all subsequent `/ui/**` requests. CSRF protection is enabled on the web filter chain (Spring Security default); Thymeleaf injects the CSRF token automatically into all `th:action` forms.

**Web security filter chain** (`SecurityConfig.webFilterChain`, `@Order(3)`, `securityMatcher("/ui/**")`):
- `GET /ui/login` — public (login page)
- `GET /ui/events`, `GET /ui/events/{id}` — public (read-only event browsing)
- `GET /ui/venues`, `GET /ui/venues/{id}` — public
- `GET /ui/performers`, `GET /ui/performers/{id}` — public
- All other `/ui/**` — requires authentication; individual write/delete methods also use `@PreAuthorize` for role checks

**Web controllers** (`com.eventmanager.web`):

| Controller | Base path | Notes |
|---|---|---|
| `WebAuthController` | `/ui/login`, `/ui` | Login page GET; `GET /ui` redirects to `/ui/events` |
| `WebEventController` | `/ui/events` | Full CRUD; `@InitBinder` handles `datetime-local` input format |
| `WebVenueController` | `/ui/venues` | Full CRUD; city filter on list |
| `WebPerformerController` | `/ui/performers` | Full CRUD + video add/remove; name/genre filter on list |
| `WebTicketController` | `/ui/tickets` | `GET /me` (paginated "My Tickets" list) plus `POST /{id}/reserve`, `/release`, `/purchase`, `/cancel` — no admin gate, same ownership rules as the REST API |

All web controllers delegate directly to the existing services (`EventService`, `VenueService`, `PerformerService`, `TicketService`) — no duplicate business logic. Flash attributes (`RedirectAttributes.addFlashAttribute`) carry success (`successMessage`) and, for `WebTicketController` only, error (`errorMessage`) messages across the POST-redirect-GET cycle — `errorMessage` is a pattern introduced specifically for ticket actions, since `IllegalArgumentException`/`AccessDeniedException` from `TicketService` (stale status, wrong owner) are real, expected outcomes a user needs to see, not exceptional failures. `WebTicketController` catches both directly and flashes the message rather than letting them propagate to `GlobalExceptionHandler`, which (being a `@RestControllerAdvice` with no package/type scoping) applies to every controller app-wide including these `@Controller` classes, and would otherwise hand the browser a raw JSON body instead of a redirect back to an HTML page.

**Redis (hold store) outages** — `TicketHoldService` throws `ReservationsUnavailableException` (mapped to a JSON 503 by `GlobalExceptionHandler`) when Redis is unreachable or times out. In the web UI it is caught too: the reserve, release and purchase POSTs flash `WebTicketController.RESERVATIONS_UNAVAILABLE_MESSAGE` ("Reservations are temporarily unavailable, please try again in a moment.") as `errorMessage` and redirect where they normally would. The two GET pages that read holds — `GET /ui/tickets/me` (`getMyTickets`) and `GET /ui/events/{id}` (`getNumAvailableTickets`/`getAvailableTickets`) — can't redirect (they'd redirect to themselves), so they render normally with that message as a model `errorMessage`, an empty ticket page (`WebTicketController.emptyPage`), and a `ticketsUnavailable` flag that suppresses the "no tickets" empty-state text; the event page shows "—" for the available count. Cancel never reads Redis, so it has no such catch. With Redis fully down, the page's `@Cacheable` reads (`getEventById` etc.) don't fail either: cache errors become misses that read Postgres (see [Redis caching](#redis-caching)), so the page still renders as HTML with this message.

**`datetime-local` binding** — HTML `<input type="datetime-local">` produces values in the format `yyyy-MM-dd'T'HH:mm` (no seconds). Spring MVC's default `LocalDateTime` converter expects full ISO-8601. `WebEventController` registers a `PropertyEditorSupport` via `@InitBinder` that parses and formats `LocalDateTime` using `DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")`, avoiding any change to `EventRequest` or application.yml.

**Delete pattern** — HTML forms only support GET and POST. Delete actions use `POST /ui/{entity}/{id}/delete` with a JavaScript `confirm()` dialog on the submit button. No `HiddenHttpMethodFilter` is needed.

**Thymeleaf templates** (`src/main/resources/templates/`):

| File | Purpose |
|---|---|
| `login.html` | Standalone login card; no nav |
| `fragments/nav.html` | `th:fragment="nav"` — Bootstrap 5 navbar included in every page via `th:replace`; uses `sec:authorize` to show/hide Login vs. username + Logout, and to show a "My Tickets" link only when authenticated |
| `events/list.html` | Card grid of all events; Create button visible to authenticated users |
| `events/view.html` | Event detail: venue link, performer badges, ticket counts (total + live available count), and a paginated "Available Tickets" list with a per-ticket Reserve form (any authenticated user; anonymous visitors see a "Log in to reserve" link instead) |
| `events/form.html` | Create/edit form; venue select dropdown, performer checkboxes; reused for both create (`POST /ui/events`) and edit (`POST /ui/events/{id}/edit`) via conditional `th:action` |
| `venues/list.html` | Table with city filter form |
| `venues/view.html` | Venue detail |
| `venues/form.html` | Create/edit form |
| `performers/list.html` | Card grid with name/genre search |
| `performers/view.html` | Performer detail; admin panel for adding/removing video URLs inline |
| `performers/form.html` | Create/edit form (name, genre, bio only — videos managed on the view page) |
| `tickets/my-tickets.html` | Paginated list of the current user's own tickets across all events; status badges for `AVAILABLE`/`RESERVED`/`PAYING`/`SOLD`; Purchase (inline `paymentToken` text input — no `paymentRequestId` field, `TicketService` generates one) + Release forms for `RESERVED` tickets, Cancel for `SOLD` ones; empty state and `successMessage`/`errorMessage` banners |

**`sec:authorize` in templates** — `thymeleaf-extras-springsecurity6` provides the `sec:` namespace. Admin-only buttons (Create venue, Edit/Delete venue, Edit/Delete performer, video management panel) are wrapped in `sec:authorize="hasRole('ADMIN')"` so they are not rendered for non-admin users. The server-side `@PreAuthorize` annotation on each controller method enforces the same rules independently.

**URL summary:**

| Method | Path | Auth | Action |
|---|---|---|---|
| GET | `/ui` | public | Redirect to `/ui/events` |
| GET | `/ui/login` | public | Login page |
| POST | `/ui/login` | public | Spring Security processes credentials |
| POST | `/ui/logout` | authenticated | Invalidates session |
| GET | `/ui/events` | public | List all events |
| GET | `/ui/events/{id}` | public | View event |
| GET | `/ui/events/new` | ADMIN | New event form |
| POST | `/ui/events` | ADMIN | Create event |
| GET | `/ui/events/{id}/edit` | ADMIN | Edit form pre-filled from existing event |
| POST | `/ui/events/{id}/edit` | ADMIN | Update event |
| POST | `/ui/events/{id}/delete` | ADMIN | Delete event |
| GET | `/ui/venues` | public | List venues (optional `?city=`) |
| GET | `/ui/venues/{id}` | public | View venue |
| GET | `/ui/venues/new` | ADMIN | New venue form |
| POST | `/ui/venues` | ADMIN | Create venue |
| GET | `/ui/venues/{id}/edit` | ADMIN | Edit form |
| POST | `/ui/venues/{id}/edit` | ADMIN | Update venue |
| POST | `/ui/venues/{id}/delete` | ADMIN | Delete venue |
| GET | `/ui/performers` | public | List performers (optional `?name=` or `?genre=`) |
| GET | `/ui/performers/{id}` | public | View performer; admin video panel |
| GET | `/ui/performers/new` | ADMIN | New performer form |
| POST | `/ui/performers` | ADMIN | Create performer |
| GET | `/ui/performers/{id}/edit` | ADMIN | Edit form |
| POST | `/ui/performers/{id}/edit` | ADMIN | Update performer |
| POST | `/ui/performers/{id}/videos/add` | ADMIN | Add video URL |
| POST | `/ui/performers/{id}/videos/delete` | ADMIN | Remove video URL |
| POST | `/ui/performers/{id}/delete` | ADMIN | Delete performer |
| GET | `/ui/tickets/me` | authenticated | Paginated list of the caller's own tickets (`?page=&size=`) |
| POST | `/ui/tickets/{id}/reserve` | authenticated | Body: `eventId` (hidden field, so both success and failure redirect back to the event page); redirects to `/ui/events/{eventId}` |
| POST | `/ui/tickets/{id}/release` | authenticated | Redirects to `/ui/tickets/me` |
| POST | `/ui/tickets/{id}/purchase` | authenticated | Body: `paymentToken` (no `paymentRequestId` field — `TicketService` generates one); redirects to `/ui/tickets/me`. Success is flashed only when the returned ticket is `SOLD`: a payment-service *decline* returns normally (ticket moved back to `AVAILABLE`, not an exception), so it is detected from the returned status and flashed as an `errorMessage`. That check was missing at first, and declined users were told "Ticket purchased!"; `WebTicketControllerTest` now covers it. `TicketPaymentInProgressException`/`PaymentServiceUnavailableException` are caught and flashed as `errorMessage`s too; the 502 message says the ticket is held as `PAYING` and to contact support, since nothing resolves it automatically |
| POST | `/ui/tickets/{id}/cancel` | authenticated | Refunds through MockPay, then cancels; redirects to `/ui/tickets/me` with "Ticket cancelled and refunded.", or a flash error if the refund failed (the ticket stays SOLD) |

### gRPC API server

A third transport alongside the REST API and the Thymeleaf web UI, all three calling the same
`EventService`/`TicketService`/`VenueService`/`PerformerService` beans — no business logic is
duplicated.

**Proto and codegen:** three files, one proto package (`eventmanager.api.v1`) / Java package
(`com.eventmanager.grpc.api`) — `event_manager_api.proto` (`EventGrpcService`, `TicketGrpcService`,
plus the shared `VenueMessage`/`PerformerMessage`), `venue_api.proto` (`VenueGrpcService`), and
`performer_api.proto` (`PerformerGrpcService`), both importing `event_manager_api.proto` for the
shared messages. Dates/decimals travel as plain strings (not `google.protobuf.Timestamp`/typed
decimal), nullable fields use the `optional` keyword, and statuses travel as plain strings (not
proto enums, since `EventStatus`/`TicketStatus` both declare `AVAILABLE` and proto enums are flat
per-file). `protobuf-maven-plugin` generates the code on every `mvn
compile`, no separate step.

**Classes** (`com.eventmanager.grpcserver`):
- `GrpcServerProperties` — `grpc-api.enabled` (default `true`, `false` in application-test.yml so
  `mvn test` never binds a real socket), `grpc-api.port` (default `9091`), and a nested
  `grpc-api.tls.*` block (`enabled`, `cert-chain-file`, `private-key-file`; off by default).
- `GrpcServerLifecycle` — a `SmartLifecycle` bean; builds a `NettyServerBuilder` registering all
  four `*GrpcServiceImpl` beans, each wrapped with `JwtServerInterceptor`. Hand-built from plain
  grpc-java — no `net.devh` starter.
  When `grpc-api.tls.enabled`, attaches an `SslContext` built via `GrpcSslContexts.forServer(certChainFile,
  privateKeyFile)` before starting (grpc-java wants a PEM cert chain + PEM private key, a different
  shape from Tomcat's PKCS12/JKS keystore — see `certs/generate-dev-certs.sh`, which generates a
  matching self-signed dev cert in both formats from one key pair).
- `JwtServerInterceptor` — the entire auth layer for gRPC traffic (none of the servlet filter chain
  below sees it). Validates `authorization: Bearer <jwt>` gRPC metadata using the same
  `JwtTokenProvider`/`UserDetailsServiceImpl` the REST `JwtAuthenticationFilter` uses; no token →
  proceeds anonymously (public RPCs still work); invalid/expired token → immediate `UNAUTHENTICATED`.
  Attaches the resolved `SecurityContext` via gRPC's own `Context`, not `SecurityContextHolder`
  directly.
- `GrpcCallSupport` — every RPC runs through `run` (public), `runAuthenticated` (authenticated-only,
  throws `UNAUTHENTICATED` if unresolved), or `runAdmin` (`ROLE_ADMIN`-only, throws
  `PERMISSION_DENIED`) — copying the gRPC `Context`'s `SecurityContext` into
  `SecurityContextHolder` only for the duration of the call, which is what lets
  `TicketService.currentUserId()` resolve the right caller with zero changes to `TicketService`
  itself.
- `GrpcValidationSupport` — runs a mapped REST DTO through the real `jakarta.validation.Validator`
  bean before every Create/Update RPC delegates to the business service, since proto3 has no
  `@Valid` equivalent of its own.
- `GrpcExceptionMapper` — the gRPC-transport equivalent of `GlobalExceptionHandler`:
  `ResourceNotFoundException`→`NOT_FOUND`, `AccessDeniedException`→`PERMISSION_DENIED`,
  `ConstraintViolationException`→`INVALID_ARGUMENT`, every ticket-status-machine violation
  (`IllegalArgumentException`)→`FAILED_PRECONDITION`, `ReservationsUnavailableException`→`UNAVAILABLE`,
  `TicketPaymentInProgressException` and `NoTicketsAvailableException`→`FAILED_PRECONDITION`
  (409-equivalents), `PaymentServiceUnavailableException`→`UNAVAILABLE` (502-equivalent), a
  malformed date-time string (`DateTimeParseException`, e.g. a bad `ListEventsRequest.start`)→
  `INVALID_ARGUMENT`, anything else→`INTERNAL`.
- `EventGrpcServiceImpl`/`TicketGrpcServiceImpl`/`VenueGrpcServiceImpl`/`PerformerGrpcServiceImpl` —
  cover the full CRUD surface for events/venues/performers plus every ticket transition (including
  the full saga-style `purchaseTicket`, blocking the handling thread for up to the payment
  service's configured deadline), delegating straight to the same services the REST API uses.
  `ListEvents` takes optional `venue_id`, `performer_id`, `start` and `end` (ISO-8601 strings),
  ANDed exactly like `GET /api/v1/events` because both build the same `EventSearchCriteria` for
  `EventService.searchEvents` (or call `getAllEvents` when none is set). `ReserveAvailableTicket`
  takes an `EventIdRequest` and mirrors `POST /api/v1/events/{id}/tickets/reserve`.
  `GetMyTicketTransactions` (`PageQuery` → `TicketTransactionPageResponse`) mirrors
  `GET /api/v1/tickets/me/transactions`: dates as offset ISO-8601 strings, and no idempotency token.

**Config:** `grpc-api.*` in `application.yml` (`GRPC_API_ENABLED`/`GRPC_API_PORT` env vars, plus
`GRPC_API_TLS_*` for TLS); `grpc-api.enabled: false` in `application-test.yml`. Port `9091` exposed
in `docker-compose.yml`'s `app` service and in the Dockerfile (`EXPOSE 8080 9091`), alongside this
app's own HTTP port `8080` — distinct from MockPay's port `8000`.

**Testing:** `EventManagerApiGrpcTest` (`@SpringBootTest`, `grpc-api.enabled=true`,
`grpc-api.port=0` for an OS-assigned port) talks to the real server over a real socket via
generated `BlockingStub`s, with `EventService`/`TicketService`/`VenueService`/`PerformerService`
all mocked — see [Test classes](#test-classes).

### Exception handling
`GlobalExceptionHandler` (`@RestControllerAdvice`) maps exceptions to HTTP responses:

| Exception | Status | Notes |
|---|---|---|
| `ResourceNotFoundException` | 404 | Message from exception |
| `AccessDeniedException` | 403 | Fixed message "Access denied"; must be declared before the `Exception` catch-all or `@PreAuthorize` rejections return 500 |
| `TicketPaymentInProgressException` | 409 | A purchase attempt is already in flight for this ticket (status is already `PAYING`) — see [Payment service integration (MockPay REST client)](#payment-service-integration-mockpay-rest-client) |
| `NoTicketsAvailableException` | 409 | `POST /api/v1/events/{id}/tickets/reserve` found no unheld `AVAILABLE` ticket to reserve (sold out or everything left is held, or other callers grabbed every candidate on each of the configured retries) |
| `PaymentServiceUnavailableException` | 502 | The MockPay call itself failed (timeout, connection error, or HTTP 401/409/5xx); the ticket is left `PAYING`, and nothing reconciles it automatically yet |
| `RefundFailedException` | 502 | `cancelTicket`'s MockPay refund failed (timeout, connection error, HTTP 401/404/5xx); the ticket stays `SOLD`, and cancelling again retries the same refund safely |
| `ReservationsUnavailableException` | 503 | Redis (the reservation hold store) couldn\'t be reached or timed out: reservations fail closed rather than risk two people holding one ticket. Thrown by `TicketHoldService` for any Redis error, and immediately (without calling Redis) while the shared `RedisCircuitBreaker` is open. The web UI catches it and shows a message instead (see [Thymeleaf web UI](#thymeleaf-web-ui)) |
| `BadCredentialsException` | 401 | Fixed message "Invalid username or password" |
| `IllegalArgumentException` | 400 | Message from exception; used by `AuthService` for duplicate username/email and by `EventService` for invalid ticket counts, and by `EventSearchCriteria` when `start` is after `end` |
| `MethodArgumentTypeMismatchException` | 400 | A query/path parameter that can't be converted to its type (`?start=June-1st`, `?venueId=abc`, `/events/abc`): "Invalid value 'X' for parameter 'p': expected Long", plus an ISO-8601 hint for date-time params. Previously fell through to the catch-all as a 500 |
| `MethodArgumentNotValidException` | 400 | Returns `{ status, errors: { field: message }, timestamp }` — different shape from `ErrorResponse` |
| `Exception` (catch-all) | 500 | Generic message; logged server-side at `ERROR` (`log.error("Unhandled exception", ex)`) since this is the only place an unexpected failure is ever surfaced — the client only ever sees the generic message, never a stack trace |

`ErrorResponse` is a record `(int status, String message)` with a computed `timestamp()` method.

### Redis caching
Three services cache individual records by ID with a 1-hour TTL (tickets aren't cached, see below):

| Cache name | Service | Cacheable | CachePut | CacheEvict |
|---|---|---|---|---|
| `"events"` | `EventService` | `getEventById` | `createEvent`, `updateEvent` | `deleteEvent` |
| `"venues"` | `VenueService` | `getVenueById` | `createVenue`, `updateVenue` | `deleteVenue` |
| `"performers"` | `PerformerService` | `getPerformerById` | `createPerformer`, `updatePerformer`, `addVideo`, `deleteVideo` | `deletePerformer` |

There is **no per-ticket cache** any more: `getTicketById` checks the ticket's Redis hold and then reads Postgres on every call, because a cached "reserved" answer would outlive the hold's expiry (see reservation-holds.md). The old `"tickets"` cache and the manual evictions in `purchaseTicket` were removed with it.

`TicketService.getNumAvailableTickets(eventId)` is cached separately in a `"availableTicketCounts"` cache with its own short **5-second TTL** (configured as a per-cache override in `RedisConfig`, distinct from the 1-hour default above), keyed by `#eventId`. Unlike the caches above, nothing `@CacheEvict`s or `@CachePut`s it on `reserveTicket`/`purchaseTicket`/`releaseTicket`/`cancelTicket` — the short TTL is the only staleness control, a deliberate trade-off: it absorbs read bursts against a value that changes on nearly every ticket write, at the cost of the count being up to 5 seconds stale.

Five list/search endpoints are also cached, `@Cacheable` only (no `@CachePut`/`@CacheEvict` — list invalidation on write isn't implemented for these either, so each relies entirely on its TTL to bound staleness):

| Cache name | Service method | Key | TTL |
|---|---|---|---|
| `"allEvents"` | `EventService.getAllEvents()` | none (no-arg method — one entry for the whole list) | 30 seconds |
| `"eventSearch"` | `EventService.searchEvents(criteria)` | `#criteria.cacheKey()` (`venue=<id>,performer=<id>`); `condition = "!#criteria.hasDateBound()"`, so any search with a `start`/`end` isn't cached | 30 seconds |
| `"venuesByCity"` | `VenueService.getVenuesByCity(city)` | `#city` | 30 minutes |
| `"performersByName"` | `PerformerService.searchPerformers(name)` | `#name` | 30 minutes |
| `"performersByGenre"` | `PerformerService.getPerformersByGenre(genre)` | `#genre` | 30 minutes |

`getAllEvents` gets a much shorter TTL than the other four because it has no filter — any event create/update/delete invalidates it, so a long TTL would mean stale results after almost any write; the filtered `venuesByCity`/`performersByName`/`performersByGenre` queries are hit less often and change less often relative to reads, so a 30-minute TTL was judged an acceptable staleness/hit-rate trade-off. `"eventSearch"` stays at 30 seconds like `"allEvents"`, because any event write can change any event search. It replaced the old `"eventsByVenue"` (30 minutes) when `getEventsByVenue`/`getEventsBetween` were folded into `searchEvents`, so venue-filtered lists went from up to 30 minutes stale to up to 30 seconds. Date-bounded searches and `getAvailableTickets` remain uncached — an unbounded range of possible `start`/`end` or `page`/`size` argument combinations would fragment the cache into many near-unique, rarely-reused entries. `createAvailableTickets` (bulk-creates a whole event's worth of tickets) has no per-id cache entries to populate, so it isn't annotated. `backupAndDeleteAllForEvent` evicts nothing (there's no per-ticket cache) and relies on the 5-second TTL for `"availableTicketCounts"`. `TicketOperation` has no cache of its own — there's no `getById`-style read path for it, only writes (see **Cassandra dual-write ... and ticket backup**).

Cache is configured in `RedisConfig` with JSON serialization (`GenericJackson2JsonRedisSerializer`) and a 1-hour TTL by default. Every cache with a non-default TTL (`"availableTicketCounts"` at 5 seconds; `"allEvents"` and `"eventSearch"` at 30 seconds; `"venuesByCity"`, `"performersByName"`, `"performersByGenre"` at 30 minutes) is built from that same default config via `.entryTtl(Duration)` and registered individually with `.withCacheConfiguration(name, config)` on the `RedisCacheManager` builder — `cacheDefaults(...)` only applies to caches with no such override (`"events"`, `"venues"`, `"performers"`, at 1 hour). `EventResponse`, `VenueDto`, `PerformerDto`, and `TicketResponse` all implement `Serializable` for this reason (the cached `Long` from `getNumAvailableTickets` and the cached `List<...>` results from the list endpoints need no such treatment — `List` and the DTOs it holds are already covered).

`PaymentCacheService`'s two caches (`payment:request:*`, 24h; `payment:idempotency-token:*`, 5 min) are **not** part of this `RedisCacheManager`/`@Cacheable` system at all — like `RateLimiter`, they talk to Redis directly via `StringRedisTemplate` with ad-hoc keys and explicit per-key TTLs.

**`GenericJackson2JsonRedisSerializer`'s own no-arg `ObjectMapper` cannot serialize `java.time.LocalDateTime`** — it has no `JavaTimeModule` registered, unlike the app-wide `ObjectMapper` Spring Boot auto-configures for the REST API (which gets JSR-310 support automatically via `spring-boot-starter-json`). Every DTO with a `LocalDateTime` field (`EventResponse.eventDate`/`createdAt`/`updatedAt`, `TicketResponse.eventDate`) would throw `SerializationException` on first cache write, surfacing as a 500 on `getEventById`/`getAllEvents`/etc. — and since caching is disabled in the test profile (`spring.cache.type: none`), this class of bug is invisible to `mvn test` and only reproduces against a real Redis. `RedisConfig.redisObjectMapper()` fixes this by building its own `ObjectMapper` that replicates what the no-arg serializer does internally (all-field visibility via `setVisibility(PropertyAccessor.ALL, ANY)`, plus `activateDefaultTyping(..., NON_FINAL, PROPERTY)` so cached JSON carries `@class` metadata and deserializes back to the right concrete DTO) and additionally registers `JavaTimeModule`, then passes that mapper to `new GenericJackson2JsonRedisSerializer(objectMapper)`.

**Failure mode — fail open (cache only).** `CacheErrorHandlingConfig` (a `CachingConfigurer`) does two things:

- **Error handler.** Its `CacheErrorHandler` logs a WARN and swallows every cache get/put/evict/clear
  error (`RedisConnectionFailureException`, `QueryTimeoutException`, `SerializationException`, ...).
  A failed get counts as a miss, so the `@Cacheable` method runs and reads Postgres; a failed
  put/evict is dropped. Before this, every `@Cacheable` method threw with Redis down, and e.g.
  `GET /ui/events/{id}` returned `GlobalExceptionHandler` JSON instead of HTML.
- **Circuit breaker.** Its `cacheResolver()` wraps each cache from the `RedisCacheManager` bean (left
  unchanged) in a `CircuitBreakingCache`, all sharing the app-wide `RedisCircuitBreaker` bean. A
  stopped Redis container makes calls *hang* until `spring.data.redis.timeout` (2s), not get refused,
  so without it every cache get and put waited 2s (measured live: 6s per `GET /api/v1/events/7`, 10s
  for `GET /ui/events/7`). After one connection failure or command timeout (not other errors, e.g. a
  `SerializationException`) the breaker opens for `redis.circuit-breaker.open-duration`
  (`REDIS_CIRCUIT_BREAKER_OPEN_DURATION`, default `5s`): gets are misses, puts/evicts are dropped,
  `get(key, loader)` calls the loader, and Redis isn't touched. When the period ends, exactly one
  call is let through as a probe — success closes the breaker (INFO log), failure reopens it.

**One breaker for all Redis callers.** `RedisCircuitBreaker` (`com.eventmanager.config`, a
`@Component`) exposes `execute(redisCall, whenOpen)`; each caller supplies its own fallback, so each
keeps its own failure policy: the cache misses/drops (fail open), `RateLimiter` allows the request
(fail open), and `TicketHoldService` throws `ReservationsUnavailableException` (still **fail
closed**, 503 — just immediately). They share one breaker because they share one Redis: whichever
caller sees the first timeout opens it for all, and whichever call comes first after the open
period is the probe. `PaymentCacheService` is **not** behind it (it only runs during a purchase,
which needs a hold, so it's already short-circuited by the hold check). Measured live with Redis
stopped: before, 6s per `GET /api/v1/events/7` and 10s per `GET /ui/events/7`; with the cache-only
breaker, 2s and 4s; with the shared breaker, ~10ms for everything (reserve and the available count →
503 in ~10ms), except one probe request per 5s that takes 2s.

A dropped or skipped evict can leave a stale entry if Redis comes back with its data; the TTL bounds
it. Covered by `CacheErrorHandlingConfigTest`, `RedisCircuitBreakerTest`, and breaker tests in
`RateLimiterTest` and `TicketHoldServiceTest`.

### Data model relationships
- `Event` → `Venue`: `@ManyToOne` (an event has exactly one venue; venue is not owning side)
- `Event` ↔ `Performer`: `@ManyToMany` via join table `event_performers`; `Event` is the owning side
- `Performer` ↔ `Video`: `@ManyToMany` via join table `performer_videos` (`performer_id`, `video_id`); `Performer` is the owning side. `Video` rows are deduplicated by URL — `addVideo` reuses an existing `Video` if the URL already exists. Removing a video from a performer does not delete the `Video` row (other performers may reference it).
- `Ticket` → `Event`: `@ManyToOne` (a ticket belongs to exactly one event). A ticket has its own `id`, `description` (for tickets created since 2026-11-11, `"<id zero-padded to the event's width> Open Seating"`, e.g. `"00007 Open Seating"`: `TicketService.createAvailableTickets` inserts the event's tickets, then one native bulk `TicketRepository.writeTicketDescriptions` UPDATE writes `CONCAT(LPAD(CAST(id AS VARCHAR(20)), width, '0'), ' Open Seating')`, since ids are database-generated (IDENTITY) and only exist after the insert. The width is the digit count of the event's largest new ticket id (`ticketNumberWidth`; ids are global, not 1..N per event), so padding is per event and fixed at creation. Clients display the description as-is. Tickets created before then may have `null` or a plain `"Open Seating"`; nothing updates a description afterward), `status` (`AVAILABLE`, `RESERVED`, `PAYING`, `SOLD` — `@Enumerated(EnumType.STRING)`; there is no `CANCELLED` status — a cancelled ticket returns to `AVAILABLE`, see below), `userId` (`Long`, column `user_id`, nullable — the id of the user who reserved/bought it), `paymentRequestId` (`String`, column `payment_request_id`, nullable — stamped when a purchase attempt commits the move to PAYING and never cleared afterward), and `datePurchased` (`LocalDateTime`, column `date_purchased`, nullable — stamped only when a purchase is `APPROVED`, i.e. the moment the ticket moves to `SOLD`; like `paymentRequestId`, never cleared by a later `cancelTicket`, so it always reflects the most recent approved sale). Venue and performer details are **not** duplicated onto `Ticket`; `TicketResponse` derives `venueId`/`venueName` and a `Set<PerformerSummary>` (id + name) from `ticket.getEvent()` at read time, the same normalized approach `EventResponse` uses for `VenueDto`/`PerformerDto`. Tickets have no external create/delete API — `TicketService.createAvailableTickets(event, count)` is called synchronously from `EventService.createEvent`, once per unit of the event's own `ticketsTotal` (not venue capacity — `createEvent` rejects with `IllegalArgumentException` → 400 up front if `ticketsTotal > venue.capacity`, so a partial house never over-issues tickets), all with `status = AVAILABLE`, `description = "<padded id> Open Seating"` (see above), and `userId = null`; `TicketService.backupAndDeleteAllForEvent(eventId)` is called synchronously from `EventService.deleteEvent` to archive-then-remove them — only `SOLD` tickets are archived to Cassandra, but all of them are deleted from Postgres (see **Cassandra dual-write ... and ticket backup**). `Event.ticketsTotal` has no setter (`@Setter(AccessLevel.NONE)`) — it is fixed at creation, and the update payload (`UpdateEventRequest`) has no `ticketsTotal` field at all (see [DTO separation](#dto-separation)). There is no live "tickets remaining" counter on `Event`/`EventResponse`; the number of AVAILABLE tickets is always computed on demand from Postgres (see `TicketService.getNumAvailableTickets`/`EventService.getNumAvailableTickets` under **Ticket status state machine**). `Event` also carries a `status` (`EventStatus`: `AVAILABLE` or `DELETING`, `@Enumerated(EnumType.STRING)`) set to `AVAILABLE` on create and `DELETING` at the start of `deleteEvent` — see **Cassandra dual-write ... and ticket backup** below for the full delete sequence.
- `Ticket.userId` and JWT-driven ownership rules: there is no generic status-update operation — `TicketService` exposes one method per valid transition (`reserveTicket`, `releaseTicket`, `purchaseTicket`, `cancelTicket`, plus `reserveAvailableTicket`, a second entry point to the reserve transition that picks the ticket itself), plus a shared `currentUserId()`. Reserving and releasing are Redis holds that expire on their own, not Postgres writes — see [Reservation holds (Redis)](#reservation-holds-redis); the Postgres transitions (the purchase saga and cancel) load the ticket under a row lock first (`SELECT ... FOR UPDATE`). The `user_id` is never accepted from the client — `currentUserId()` reads the authenticated username off `SecurityContextHolder.getContext().getAuthentication().getName()` (populated by `JwtAuthenticationFilter` for custom JWTs, or by Spring's OAuth2 resource server support for RS256 tokens — both put the username in the `Authentication`'s name) and resolves it to a `User.id` via `UserRepository.findByUsername`, throwing `ResourceNotFoundException` (404) if the username has no matching row. `reserveTicket(id)` requires the ticket to be `AVAILABLE` in Postgres and not already held (else `IllegalArgumentException` → 400) and places a Redis hold for the caller that expires on its own; Postgres is not written, and reads report the ticket as `RESERVED` while the hold lasts. `releaseTicket(id)` deletes the caller's hold: not held or already expired → 400, held by another user → `AccessDeniedException` → 403; Postgres is again not written. `purchaseTicket(id, paymentToken, paymentRequestId)` resolves the caller's id and delegates to an internal overload; it is a **saga, not a single validate-and-save call** — see **Ticket status state machine** and **Payment service integration (MockPay REST client)** below. Its first transaction requires the ticket to be `AVAILABLE` in Postgres and held by the caller in Redis (no hold, e.g. expired → 400; 409 if it's already `PAYING` — a concurrent attempt in flight; another user's hold → `AccessDeniedException` → 403 — reusing `GlobalExceptionHandler`'s existing mapping, so the response body is the same fixed `"Access denied"` message as a `@PreAuthorize` rejection), sets `userId` to the caller, and commits the move to PAYING; the hold is deleted after that commit. A REST call to the MockPay payment service happens next with no transaction open. A second transaction then commits PAYING→`SOLD` (recording a `PURCHASE` `TicketOperation`) or PAYING→`AVAILABLE` with `userId` cleared (recording a `PAYMENT_DECLINED` `TicketOperation`), depending on the outcome; if the payment call itself fails, the ticket is left `PAYING` with no operation recorded. `cancelTicket(id)` requires the ticket's current status to be `SOLD` (else 400) *and* the caller's id to equal the ticket's existing `userId` (else 403); unlike before, there is no `CANCELLED` status to move to — it first refunds the purchase through MockPay (with no transaction open; a failed refund → 502 and the ticket stays `SOLD`), then moves the ticket back to `AVAILABLE` and clears `userId` (so it can be reserved and sold again), and records a `CANCEL` `TicketOperation` as the durable record that this ticket was purchased and then cancelled (since the ticket row itself no longer retains any trace of that history once its `userId` is cleared). `TicketController`'s `reserveTicket`/`releaseTicket`/`purchaseTicket`/`cancelTicket` are all `isAuthenticated()`, not `hasRole('ADMIN')`, precisely so any user can reserve/release/buy/cancel a ticket for themselves — see **Authorization model**.
- `TicketOperation` has no JPA association to `Ticket`/`Event`/`User` — `eventId`, `ticketId`, and `userId` are plain foreign-key columns on a flat audit-log row, since nothing reads an operation back through a relation. One is recorded by `TicketService.recordOperation` whenever a `purchaseTicket` call resolves (`PURCHASE` on approval, `PAYMENT_DECLINED` on decline — not written if the payment-service call itself fails) and on every `cancelTicket` (`CANCEL`) call — see **Cassandra dual-write (events, performers, and ticket operations) and ticket backup** for the full field list and dual-write/deletion behavior.
- All associations are `FETCH_TYPE.LAZY`; `EventRepository` uses JPQL `JOIN FETCH` queries (`findByIdWithDetails`, and `findAllWithDetails`, ordered by event date) plus a JPA Specification for filtered listing (`EventSpecifications.matching(EventSearchCriteria)`, which fetch-joins venue and performers and matches a performer through a subquery, so each returned event keeps its full performer list), and `PerformerRepository` uses `LEFT JOIN FETCH` queries (`findAllWithVideos`, `findByIdWithVideos`, etc.) to load associations in a single query and avoid N+1. `LEFT JOIN FETCH` is used for performers so that performers without any videos are still returned. `TicketRepository.findByEventIdAndStatus` fetch-joins `ticket.event` and `event.venue` (both `@ManyToOne`, safe to paginate); `event.performers` is a collection association, so pairing a `JOIN FETCH` on it with pagination would trigger Hibernate's in-memory pagination — it is left lazy and loads per distinct event, inside the same read-only transaction, while mapping to `TicketResponse`. `TicketRepository` also has `findByIdForUpdate` (`@Lock(PESSIMISTIC_WRITE)`, deliberately without `JOIN FETCH`, so only the ticket row is locked). The hold-aware queries are `findAvailableExcluding`/`countAvailableExcluding` (AVAILABLE minus held ids), `findOwnedOrHeld` (My Tickets), and `findStatusById` (a committed-status re-read), see reservation-holds.md.

### Ticket status state machine

`TicketStatus` has four values (`AVAILABLE`, `RESERVED`, `PAYING`, `SOLD` — still no `CANCELLED`).
**`RESERVED` is not stored in Postgres**: a reservation is a Redis hold that expires on its own, and
`RESERVED` is what reads report while one exists — see [Reservation holds (Redis)](#reservation-holds-redis).
Postgres stores `AVAILABLE`, `PAYING`, and `SOLD`. `purchaseTicket` calls the MockPay payment service
(REST) between its two Postgres transitions — see **Payment service integration (MockPay REST client)** below.

```
   reserveTicket(id) /           purchaseTicket(id, token, reqId)   [payment service call]
   reserveAvailableTicket(event)
   ┌───────────────────►┌───────────►┌──────────────►┌─── APPROVED ────►┌──────
   │  Redis hold for     RESERVED     caller must      PAYING             SOLD
   │  the caller (TTL)   (Redis only)  hold it;              │
AVAILABLE◄────────────────┘            hold deleted          │ DECLINED
   userId=null   releaseTicket(id),    after commit          ▼
        ▲        or the hold expires                     AVAILABLE (userId cleared)
        └───────────────────────── cancelTicket(id) ──────────┘ (from SOLD)
                                    clears userId
```

| Transition | Method | Precondition (else 400, or 409 for PAYING) | Ownership check (else 403) | Result |
|---|---|---|---|---|
| → RESERVED | `reserveTicket(id)` | status is `AVAILABLE` and not already held | none — anyone can reserve an open ticket | a Redis hold for the caller, expiring after `ticket-reservation.hold-ttl` (default 2 minutes; docker compose sets 10); **Postgres unchanged** |
| → RESERVED | `reserveAvailableTicket(eventId)` — same transition, ticket chosen by the server | event exists (else 404); some ticket is `AVAILABLE` and not held (else **409**, `NoTicketsAvailableException`) | none | a hold on the lowest-id such ticket the caller wins |
| RESERVED → AVAILABLE | `releaseTicket(id)`, **or the hold's TTL lapsing** | the caller holds it (not held / expired → 400) | the hold's user is the caller (else 403) | hold deleted; Postgres unchanged |
| RESERVED → PAYING | `purchaseTicket(id, paymentToken, paymentRequestId)` — Txn 1 (`beginPayment`) | status is `AVAILABLE` and the caller holds it (no hold → 400), **else 409 if already `PAYING`** (a concurrent attempt is in flight) | the hold's user is the caller (else 403) | status = `PAYING`, `userId` = caller; `paymentRequestId` stamped (caller-supplied or generated); the hold is deleted after this commits |
| PAYING → SOLD / AVAILABLE | same call, Txn 2 (`completePayment`), after the payment call returns | n/a (status is already `PAYING` from Txn 1) | n/a | APPROVED → `SOLD`, `datePurchased` stamped to now, records `PURCHASE`; DECLINED → `AVAILABLE` + `userId=null` (`datePurchased` untouched), records `PAYMENT_DECLINED`; call failure (timeout/connection error) → **ticket stays `PAYING`**, no operation recorded, throws `PaymentServiceUnavailableException` (502) |
| SOLD → AVAILABLE | `cancelTicket(id)`: Txn 1 (`beginCancel`) validates, the MockPay refund runs with no transaction open, Txn 2 (`completeCancel`) re-validates and writes | status is `SOLD` | caller's id equals ticket's `userId` | the purchase's MockPay payment is refunded in full (nothing to refund for a simulated purchase); `userId` = `null`, status = `AVAILABLE`; records a `CANCEL` `TicketOperation` carrying the refund id. Refund failure → `RefundFailedException` (502), **ticket stays `SOLD`**, nothing recorded |

- **The PAYING→409 check is distinct from the generic "not RESERVED" 400**: `beginPayment` checks `status == PAYING` first and throws `TicketPaymentInProgressException` (409 — a conflict with an attempt already in flight) before the ordinary "not AVAILABLE / no hold" checks (400 — a precondition failure), so a double-submitted purchase request never starts a second concurrent payment-service call for the same ticket. That guarantee depends on `beginPayment` reading the ticket under the row lock described below; the unlocked check alone didn't hold up under concurrency.
- **`purchaseTicket` is a saga, not one transaction** — `beginPayment` (RESERVED→PAYING) and `completePayment` (PAYING→SOLD/AVAILABLE) are each their own short transaction via `TransactionTemplate`, with the (up to 120-second) payment-service call running with no transaction open at all in between — see [I/O model](#io-model) and docs/payment-service-integration.md, "Why two transactions instead of one".
- **No `CANCELLED` status** — cancelling a `SOLD` ticket returns it all the way to `AVAILABLE` (the same end state `releaseTicket` produces), not a terminal dead state, so a cancelled ticket can be reserved and sold again.
- **`userId` is the ownership token**: during a reservation the owner lives only in the Redis hold. The Postgres `userId` is set when a purchase moves the ticket to `PAYING`, and cleared on the paths back to `AVAILABLE` (`cancelTicket`, and a `DECLINED` purchase outcome), so every `AVAILABLE` ticket has `userId = null` in Postgres as an invariant. It is never accepted from the client — see **Data model relationships** for how `currentUserId()` resolves it from the JWT.
- **`paymentRequestId` is not an ownership token and is never cleared** — once a ticket has gone through `beginPayment` at least once, its most recent `paymentRequestId` stays on the row (visible in `TicketResponse`) regardless of how that attempt resolved, for support/reconciliation lookups. It has no bearing on which transitions are valid.
- **`datePurchased` is stamped only on an APPROVED outcome** (the RESERVED/PAYING→`SOLD` edge) and, like `paymentRequestId`, is never cleared afterward — including by `cancelTicket`, which returns the ticket to `AVAILABLE` but leaves `datePurchased` as a record of the most recent sale. A ticket that has never been sold has `datePurchased = null`.
- **`purchaseTicket`/`cancelTicket` write an audit row** (`TicketOperation` — `PURCHASE`, `PAYMENT_DECLINED`, or `CANCEL`) — the only durable record that a ticket was ever sold, declined, or cancelled, since the ticket row itself loses most of that history once `userId` is cleared. `reserveTicket`/`releaseTicket` don't log operations, and neither does a purchase attempt whose payment call itself fails (nothing was resolved to record).
- **Reservations are Redis holds** — see [Reservation holds (Redis)](#reservation-holds-redis). They replaced two earlier designs: Postgres `RESERVED` rows with a `SELECT ... FOR UPDATE` row lock on reserve (which had fixed a race where 6 concurrent reserves of one ticket all returned 200 while only one user really owned it), and `FOR UPDATE SKIP LOCKED` for reserve-next. Under holds, Redis's `SET NX` is the arbiter: of concurrent reserves of one ticket, exactly one wins.
- **Postgres row locks still guard the purchase saga and cancel.** `beginPayment`, `completePayment`, `beginCancel` and `completeCancel` (the two transactions of `cancelTicket`, which refunds through MockPay between them) load the ticket via `TicketService.lockTicketOrThrow` → `TicketRepository.findByIdForUpdate` (`SELECT ... FOR UPDATE`, held only within each short transaction, never across the payment-service call). Without it, `beginPayment`'s `PAYING`→409 guard was racy: 5 concurrent purchases of one ticket → **3× 200 and 3 `PURCHASE` operations**, a triple charge against a real payment service. With the lock: 1× 200, 4× 409. It's a pessimistic lock rather than `@Version` because there's no migration tool, and `ddl-auto: update` would add a `version` column that's NULL on every existing row.
- **Initial state**: tickets are created `AVAILABLE` with `userId = null` as a side effect of `POST /api/v1/events` (`TicketService.createAvailableTickets`, one per unit of `ticketsTotal`) — there is no direct "create ticket" entry point.
- All transitions require authentication but not `ROLE_ADMIN` — ownership (`userId` match), not role, is what gates `release`/`purchase`/`cancel`; see **Authorization model**.
- **No live "available" counter is stored anywhere** — `Event.ticketsTotal` is a fixed capacity set at creation (immutable; no setter), not a count these transitions decrement/increment. The number of tickets currently `AVAILABLE` is computed on demand: `TicketService.getNumAvailableTickets(eventId)` runs `TicketRepository.countAvailableExcluding(eventId, heldIds)` against Postgres directly (`AVAILABLE` minus the event's live Redis holds), `EventService.getNumAvailableTickets(id)` delegates to it, and `GET /api/v1/events/{id}/tickets/available/count` (public) exposes it over the API. The result is cached in Redis for 5 seconds (see **Redis caching**) — short enough that it's still effectively live for this kind of read, but not evicted by any of these transitions, so a read can be up to 5 seconds stale. A ticket moving through `PAYING` is not `AVAILABLE`, so it's correctly excluded from this count for the whole duration of a purchase attempt, not just once it reaches `SOLD`. This replaced an earlier design where `POST /api/v1/events/{id}/tickets/{reserve,release}` mutated an aggregate `ticketsAvailable` counter on `Event` directly — that counter and both endpoints are gone.

### Reservation holds (Redis)

A reservation is a **hold**: a Redis key that expires on its own after `ticket-reservation.hold-ttl`
(`TICKET_RESERVATION_HOLD_TTL`, default `2m`; `docker-compose.yml` sets `10m`). Implemented 2026-11-12
from docs/redis-reservation-holds.md, with differences recorded at the top of that document.

**The model.** A held ticket stays `AVAILABLE` in Postgres, with no `userId`. "Available to reserve"
means `AVAILABLE` in Postgres **and** not held in Redis, and `RESERVED` is what reads report while a
hold exists. Because Postgres never changes during a hold, an expired hold needs no cleanup: the
ticket simply stops being excluded. That removes the proposal's riskiest parts: no keyspace-notification
listener, no sweep job, and no separate pool of available ids to keep in sync with Postgres. Only a
purchase writes Postgres.

**Keys** (`TicketHoldService`):

| Key | Type | Contents |
|---|---|---|
| `hold:ticket:{ticketId}` | string with a `PX` TTL | `"<userId>:<expiresAtMillis>"`; its existence is the hold |
| `holds:event:{eventId}` | sorted set | the event's held ticket ids, scored by expiry, used to exclude them from Postgres queries |
| `holds:user:{userId}` | sorted set | the user's held ticket ids, scored by expiry, for My Tickets |

Every multi-key change is a Lua script, so it's atomic.
- **Placing a hold:** `SET NX PX`, then `ZADD` to both indexes, using Redis's own clock (`TIME`) for the expiry, so the key's TTL and its index score always agree.
- **Releasing:** deletes only if the stored user is the caller.
- **Reading an index:** first prunes members past their expiry (`ZREMRANGEBYSCORE -inf now`).
- **Index cleanup:** each index's own TTL is pushed to the hold TTL + 60 s on every hold, so an idle index disappears by itself.

**Operations.**
- **Reserve by id:** requires `AVAILABLE`. `SET NX` decides who wins (else 400 "current status is RESERVED"). Afterwards, the committed status is re-read (`findStatusById`); if a purchase just moved the ticket to `PAYING`, the hold is given back.
- **Reserve next:** tries the 20 lowest-id unheld `AVAILABLE` tickets in turn. If none exist → 409 at once; if all were grabbed concurrently → backs off and retries (`ticket-reservation.max-retries`).
- **Release:** owner-checked delete. Not held / expired → 400; held by someone else → 403.
- **Purchase:** `beginPayment` (row-locked) requires `AVAILABLE` plus the caller's hold (no hold → 400 "it isn't reserved…", another user's → 403). It moves the ticket to `PAYING` with `userId` = caller, and only **after** that commits deletes the hold, so nobody can grab the ticket in between.
- **Reads:**
  - `getTicketById` checks Redis **first**, then Postgres, and is no longer cached (a cached "reserved" answer would outlive the hold).
  - The available list and count exclude held ids (`findAvailableExcluding`/`countAvailableExcluding`).
  - `getMyTickets` returns `userId = caller OR id IN caller's held ids` (`findOwnedOrHeld`), overlaying holds with one `MGET`.
  - Held tickets carry `holdExpiresAt`, which the React My Tickets page shows as "Held until 2:23 PM (in 10 minutes)".

**Failure mode: fail closed.** Every Redis call goes through `TicketHoldService.redis(...)`, which
turns any Redis error into `ReservationsUnavailableException` (503 REST, `UNAVAILABLE` gRPC). It's a
dedicated exception because a global mapping of Spring's Redis exceptions would also catch e.g.
Postgres's `QueryTimeoutException`. An outage on an open connection shows up as a *command timeout*,
and Lettuce's default timeout is 60 s, which stalled every request for a minute during an outage. So
`spring.data.redis.timeout`/`connect-timeout` are now `2s` (`REDIS_TIMEOUT`, `REDIS_CONNECT_TIMEOUT`).
`redis(...)` also goes through the shared `RedisCircuitBreaker` (see [Redis caching](#redis-caching)):
after one connection failure or timeout from any Redis caller, it throws `ReservationsUnavailableException`
immediately for `redis.circuit-breaker.open-duration` (5 s) without calling Redis, so reservations still
fail closed but don't make each request wait 2 s.

**Known gap.** If a hold expires during the milliseconds of a purchase's first transaction, another
user could win a new hold on a ticket that is about to become `PAYING`; their later purchase then gets
a 409/400. The status re-read in reserve narrows this window but doesn't close it.

**Verified live** against Postgres and Redis with a 20 s hold:
- **Reserving:** Postgres is not written, and `GET /tickets/{id}` reports `RESERVED` with the holder and expiry.
- **Exclusion:** the ticket is left out of the available list and count.
- **Other users:** they get 400 on reserve and 403 on release.
- **Expiry:** after 20 s, with nothing else running, the ticket was available again.
- **Concurrency:** 5 concurrent reserve-next calls on a 3-ticket event → 3 distinct tickets and 2× 409.
- **Purchase:** reserve → purchase → `SOLD`, with the hold consumed.
- **Redis stopped:** 503 in about 4 s before the circuit breaker (the rate limiter, which fails open, and then the hold check each waited out the 2 s timeout); with it, about 10 ms, except for one 2 s probe request every 5 s.

### Payment service integration (MockPay REST client)

Ticket purchases are charged through **MockPay**, a local mock payment service modelled on Square,
over REST. See docs/payment-service-integration.md for the full design.

**The spec and codegen:**
- **The contract** is `api-specs/mockpay/openapi.json`, MockPay's OpenAPI 3.1 spec downloaded
  from its `/openapi.json`.
- **`openapi-generator-maven-plugin`** generates a client from it on every build into
  `target/generated-sources/openapi`. It uses generator `java` with library `restclient` (Spring's
  `RestClient`) and writes three packages:
  - `com.eventmanager.payment.mockpay.api`: `PaymentsApi` and the other APIs
  - `.model`: `PaymentCreate`, `PaymentOut` and the other models
  - `.invoker`: `ApiClient`
- **Generator version** is pinned to 7.12.0. Later releases generate code for Spring 6.2 and Jackson
  2.18+, which Spring Boot 3.2 lacks.
- **The Dockerfile** copies `api-specs/` into the build stage.
- **Only `PaymentServiceClient`** uses the generated classes.
- **Before 2026-12-20** the client was gRPC, built from a `payment_service.proto` that no real
  service implemented. The proto, `PaymentGrpcConfig` and the `PENDING` outcome were removed.

**Classes:**
- **`PaymentServiceProperties`** (`payment-service.*`):
  - `enabled` (`PAYMENT_SERVICE_ENABLED`, default `true`)
  - `base-url` (`PAYMENT_SERVICE_URL`, default `http://localhost:8000`)
  - `api-key` (`PAYMENT_SERVICE_API_KEY`, no default; MockPay's local test key is `sk_test_demo`,
    sent as a Bearer token)
  - `currency` (`USD`)
  - `deadline` (120s, the read timeout)
  - `connect-timeout` (5s)

  A startup `WARN` is logged if payments are enabled with no API key.
- **`MockPayClientConfig`** (`com.eventmanager.config`) builds the `PaymentsApi` bean on a
  `RestClient` with those timeouts, base URL and key. It opens no connection until a purchase, so
  the app starts without MockPay running.
- **`PaymentServiceClient`:** `purchaseTicket` sends `POST /v1/payments` with:
  - `amount_cents`: the price × 100;
  - `currency`;
  - `source_token`: the caller's `paymentToken`;
  - `idempotency_key`: the `paymentRequestId`. A replay returns the original payment, not a second
    charge.

  It maps the response:

  | MockPay response | Outcome |
  |---|---|
  | `COMPLETED` | `APPROVED`; confirmation id = MockPay's payment id |
  | `FAILED` (`card_declined`, `insufficient_funds`) | `DECLINED` |
  | 400 (`invalid_source_token`, nothing charged) | `DECLINED` |
  | 409 idempotency conflict, 401, 5xx, timeout, connection error | `ERROR` (ticket stays `PAYING`, 502) |

  It never throws, so `TicketService` doesn't need separate handling for "declined" and "the call
  failed". `getPaymentStatus(paymentId)` is `GET /v1/payments/{payment_id}`; MockPay can't look a
  payment up by idempotency key.
- **Disabling the call (`payment-service.enabled=false`):** `PaymentServiceClient.purchaseTicket`
  and `getPaymentStatus` return a simulated `APPROVED` outcome without calling MockPay:
  - the confirmation id is `SIMULATED-<uuid>`;
  - the idempotency token is the `paymentRequestId`.

  The switch lives in the client rather than in `TicketService`, so the purchase saga runs as
  normal: RESERVED → PAYING → SOLD, `datePurchased` stamped, a `PURCHASE` operation recorded.
  Simulated sales stay visible in the audit trail:
  `SELECT * FROM ticket_operations WHERE payment_confirmation_details LIKE 'SIMULATED-%'`.

  A `WARN` is logged at startup while it's off. `docker-compose.yml` defaults it to `false`.
  `PAYMENT_SERVICE_ENABLED=true docker compose up -d app` charges through MockPay on the host
  (`http://host.docker.internal:8000`, key `sk_test_demo`). **Dev/demo only:** disabled in a real
  deployment means every purchase succeeds without anyone being charged. `application.yml` defaults
  to `true`, and `k8s/deployment.yml` doesn't override it.
- **Refunds on cancel:** `PaymentServiceClient.refundPayment` sends a full refund keyed
  `refund-<paymentId>` (`201`/`200` → refunded; `400 refund_exceeds_payment` → already refunded;
  anything else → error, and `cancelTicket` throws `RefundFailedException`, 502, leaving the ticket
  `SOLD`). `cancelTicket` validates, refunds with no transaction open, then writes; see
  docs/payment-service-integration.md, "Refunds on cancel".
- **`PaymentOutcome`/`PaymentOutcomeStatus`** (`APPROVED`, `DECLINED`, `ERROR`) and
  **`RefundOutcome`** (`REFUNDED`, `ALREADY_REFUNDED`, `ERROR`): the app's own types, independent
  of the generated models.
- **`PaymentCacheService`:** see docs/payment-service-integration.md, "Redis caching", for the
  cache keys and TTLs involved in reconciling a stuck `PAYING` ticket.
- **Webhooks (planned, not implemented):** purchases and cancels stay synchronous; MockPay's
  webhooks would only settle stuck `PAYING` tickets and the cancel gap. See docs/payment-webhooks.md.
- **`TicketPaymentInProgressException`** (409) and **`PaymentServiceUnavailableException`** (502):
  see **Exception handling** above.

**Why two transactions instead of one:** see **Ticket status state machine** above and
[I/O model](#io-model). The saga exists so the (up to 120-second) payment call never holds a
Postgres connection or row lock.

### Authentication flows

**Custom JWT** (`POST /api/v1/auth/login` → `Authorization: Bearer <token>`)
`JwtTokenProvider` reads `jwt.secret` (BASE64-encoded, HMAC-SHA) and `jwt.expiration-ms` from config (`JWT_EXPIRATION_MS`, default 30 minutes since 2026-11-13, was 24 hours; there's no refresh token, so a login lasts at most that long, active or not; the React UI also signs out after an inactivity timeout, see the frontend docs). Token contains only the username as subject. On each request, `JwtAuthenticationFilter` runs before `BearerTokenAuthenticationFilter`: it validates the HMAC signature, loads `UserDetails` from DB, and sets `UsernamePasswordAuthenticationToken` in the `SecurityContext`. `validateToken` catches all JJWT exceptions including `JwtException` (catch-all for algorithm mismatches when an RS256 OAuth2 token arrives) — returning false allows `BearerTokenAuthenticationFilter` to try next.

**OAuth2 `client_credentials`** (M2M — no user login):
```bash
curl -X POST http://localhost:8080/oauth2/token \
  -u event-manager-client:secret \
  -d "grant_type=client_credentials&scope=read write"
```
Returns an RS256-signed JWT with a `scope` claim (`SCOPE_read`, `SCOPE_write`). Custom JWT filter returns false (wrong algorithm) → `BearerTokenAuthenticationFilter` validates it and produces a `JwtAuthenticationToken` with `SCOPE_*` authorities.

**OAuth2 `authorization_code`** (user-delegated):
1. `GET /oauth2/authorize?response_type=code&client_id=event-manager-client&scope=openid+read+write&redirect_uri=http://localhost:8080/authorized`
2. AS redirects browser to `/login` → user logs in with username/password via form
3. AS issues auth code, redirects to `redirect_uri?code=...`
4. `POST /oauth2/token` with `grant_type=authorization_code&code=...`
5. Returns RS256 JWT with both `scope` and `roles` claims (e.g. `["ROLE_ADMIN"]`). `JwtAuthenticationConverter` maps `roles` → `ROLE_*` authorities, so `@PreAuthorize("hasRole('ADMIN')")` works.

Registered client: `clientId=event-manager-client`, `clientSecret=secret` (BCrypt-encoded). Secret rotates on restart unless externalized.

### DTO separation
Controllers accept/return DTOs, never entities. `EventRequest` (the `POST /api/v1/events` create payload) carries `venueId`, `Set<Long> performerIds`, and `ticketsTotal`. `UpdateEventRequest` (the `PUT /api/v1/events/{id}` payload) has every `EventRequest` field *except* `ticketsTotal`, which is fixed at creation, so the update DTO doesn't offer a field whose value would be silently dropped. `EventController.updateEvent` maps it to an `EventRequest` with a placeholder `ticketsTotal(0)` before calling `EventService.updateEvent(Long, EventRequest)`, which ignores that field regardless, since `Event.ticketsTotal` has no setter. Event list filters arrive as plain query parameters (or `ListEventsRequest` fields over gRPC) and are gathered into `EventSearchCriteria`, a service-level record rather than a DTO; its constructor rejects `start` after `end` with `IllegalArgumentException` (→ 400). `EventResponse` carries embedded `VenueDto` and `Set<PerformerDto>` for reads, plus `ticketsTotal` mirroring the entity's fixed capacity — it is not a live "available" count (see `GET /api/v1/events/{id}/tickets/available/count` for that). `VideoRequest` carries a single `url` field (`@NotBlank @URL`) used by the performer video endpoints. `PerformerDto` includes `Set<String> videoUrls` as output (populated from the join); video management is done through dedicated endpoints, not through the create/update payload. `PurchaseTicketRequest` carries `paymentToken` (`@NotBlank` — a tokenized payment-method reference, never raw card data) and an optional `paymentRequestId` (a client-supplied idempotency key for the payment-service call; `TicketService` generates a UUID if omitted), used by the purchase endpoint — the only ticket write request DTO, since `reserveTicket`/`releaseTicket`/`cancelTicket` take no body (the ticket id path variable and the caller's JWT are enough) and tickets have no external create/delete request bodies. See **Payment service integration (MockPay REST client)**. `TicketResponse` embeds a lightweight `PerformerSummary` (id + name) record rather than the full `PerformerDto`, since ticket listings don't need genre/bio/video data, and also exposes `userId`, `paymentRequestId`, and `datePurchased` (all output-only, like `EventResponse.status` — there's no request DTO field for `userId` since it's always derived from the JWT, never client-supplied; `paymentRequestId` is output-only on reads but is the one field settable via the *purchase* request, not echoed back as a generic writable property; `datePurchased` is `null` until a purchase is approved and is never settable by any request DTO at all). `EventResponse.status` (`EventStatus`) is output-only, like `createdAt`/`updatedAt` — there's no corresponding field on `EventRequest`. `PagedResponse<T>` is a generic wrapper (`content`, `page`, `size`, `totalElements`, `totalPages`, `last`) built from a Spring Data `Page<S>` via the static `PagedResponse.of(page, mapper)` helper — used instead of returning `Page<T>` directly from controllers, keeping the paginated JSON shape explicit and documented in the OpenAPI schema. Mapping is done in service `toResponse()` / `toDto()` methods, not via a separate mapper library.

### Dependency injection
Three DI forms are used, each for a different reason:

**Constructor injection via `@RequiredArgsConstructor` (Lombok) — primary pattern**
Every service, controller, and security class declares dependencies as `private final` fields. Lombok generates the constructor; Spring injects the beans at startup. Dependencies are immutable and the class is testable without a Spring context (just call `new` with mocks).

| Class | Injected dependencies |
|---|---|
| `AuthController` | `AuthService` |
| `EventController` | `EventService`, `TicketService` |
| `VenueController` | `VenueService` |
| `PerformerController` | `PerformerService` |
| `TicketController` | `TicketService` |
| `AuthService` | `AuthenticationManager`, `UserRepository`, `PasswordEncoder`, `JwtTokenProvider` |
| `EventService` | `EventRepository`, `VenueRepository`, `PerformerRepository`, `VenueService`, `PerformerService`, `CassandraAsyncWriter`, `TicketService` |
| `VenueService` | `VenueRepository` |
| `PerformerService` | `PerformerRepository`, `VideoRepository`, `CassandraAsyncWriter`, `PerformerVideoEventPublisher` |
| `TicketService` | `TicketRepository`, `EventRepository`, `UserRepository`, `TicketOperationRepository`, `CassandraAsyncWriter`, `PaymentServiceClient`, `PaymentCacheService`, `PlatformTransactionManager`, `TicketReservationProperties`, `TicketHoldService` |
| `UserDetailsServiceImpl` | `UserRepository` |
| `JwtAuthenticationFilter` | `JwtTokenProvider`, `UserDetailsServiceImpl` |
| `SecurityConfig` | `UserDetailsServiceImpl`, `JwtAuthenticationFilter` |

`TicketService`'s `PlatformTransactionManager` is a framework-provided bean (Spring Boot auto-configures it for JPA), injected here rather than relied upon implicitly: `purchaseTicket` builds its own `TransactionTemplate` from the injected `PlatformTransactionManager` to run two short transactions with a slow payment-service call in between (and `reserveAvailableTicket` does the same to run each retry attempt as its own transaction) (see [I/O model](#io-model) and **Payment service integration (MockPay REST client)**).

**Field injection via `@Autowired(required = false)` — optional infrastructure beans**
`CassandraAsyncWriter` holds three optional repositories (`PerformerCassandraRepository`, `EventCassandraRepository`, `TicketOperationCassandraRepository`), all field-injected with `required = false`. `PerformerVideoEventPublisher` holds an optional `KafkaTemplate<String, VideoEvent>`, also field-injected with `required = false`. `TicketService` holds an optional `TicketCassandraRepository` the same way — field-injected directly rather than routed through `CassandraAsyncWriter`, since the ticket backup write has to be synchronous (see **Cassandra dual-write ... and ticket backup**). Spring skips injection when the beans are absent (test profile excludes Cassandra and Kafka autoconfiguration). Each method short-circuits with a null check. Constructor injection cannot express optionality without an `Optional<>` wrapper.

**`@Bean` factory methods in `@Configuration` classes — explicit bean registration**
`SecurityConfig` registers `PasswordEncoder`, `DaoAuthenticationProvider`, `AuthenticationManager`, and `CorsConfigurationSource` manually because they require configuration logic Spring cannot infer. `RedisConfig` registers a custom `RedisCacheManager` with JSON serialization and a 1-hour TTL, overriding Spring's default Java-serialization cache manager. `CacheErrorHandlingConfig` implements `CachingConfigurer` to override `errorHandler()` (cache errors are logged and swallowed) and `cacheResolver()` (wraps each cache in the shared `RedisCircuitBreaker`, which is also constructor-injected into `RateLimiter` and `TicketHoldService`) — see [Redis caching](#redis-caching). It leaves `cacheManager()` at its default `null` and gets `RedisConfig`'s bean through a constructor-injected `ObjectProvider<CacheManager>`, resolved lazily because `CachingConfigurer` beans are created before the cache manager. `AuthorizationServerConfig` registers `RegisteredClientRepository`, `JWKSource`, `JwtDecoder`, `AuthorizationServerSettings`, and `OAuth2TokenCustomizer` — all of these have `@ConditionalOnMissingBean` in the Spring Boot auto-configuration so providing them explicitly prevents any auto-config from firing.

Spring Data JPA repositories (`EventRepository`, `VenueRepository`, etc.) are registered automatically by the `spring-boot-starter-data-jpa` infrastructure — no annotation is needed on them beyond `extends JpaRepository`. `@EnableJpaRepositories(basePackages = "com.eventmanager.repository")` on `EventManagerApplication` scopes this scan to exclude the Cassandra repository package.

### I/O model
**Postgres** calls are synchronous and blocking. Spring Data JPA uses JDBC — every `findById`, `save`, and `deleteById` holds the request thread until Postgres responds. The app is servlet-based (`spring-boot-starter-web`, Tomcat), so each request occupies one thread for its full duration. Concurrency is handled via **virtual threads** (see below) rather than a reactive stack.

**Virtual threads** (`spring.threads.virtual.enabled: true` in `application.yml`) configure Tomcat to dispatch every inbound request on a Java 21 virtual thread instead of a platform thread. When a virtual thread blocks on JDBC, the underlying carrier thread is unmounted by the JVM and picks up other work — effectively giving unlimited concurrent requests without the memory and scheduling cost of thousands of platform threads. No code changes are required: all existing synchronous JDBC/JPA calls benefit automatically. This is the correct approach for a servlet-based app with blocking I/O; making service methods `@Async` with `CompletableFuture` would add a thread-hop without benefit since the request still has to wait for the result. True non-blocking Postgres would require a reactive stack (R2DBC + WebFlux), which is a significant architectural rewrite.

**Cassandra** writes are asynchronous via Spring's `@Async` mechanism. After the Postgres write commits, both `PerformerService` and `EventService` call the appropriate `CassandraAsyncWriter` method (`savePerformer`/`deletePerformer` or `saveEvent`/`deleteEvent`), which returns immediately — the actual Cassandra I/O runs on the `cassandraExecutor` virtual-thread executor (configured in `AsyncConfig`). The HTTP response is returned before the Cassandra write completes.

`@Async` requires the annotated method to be on a different bean — calling an `@Async` method on `this` bypasses the Spring AOP proxy and runs synchronously. `CassandraAsyncWriter` is a dedicated `@Service` for this reason; both `PerformerService` and `EventService` inject it via constructor and delegate to it.

`AsyncConfig` registers two named executor beans backed by `Executors.newVirtualThreadPerTaskExecutor()`:
- `cassandraExecutor` — used by `CassandraAsyncWriter`; each async Cassandra task gets its own virtual thread
- `kafkaExecutor` — used by `PerformerVideoEventPublisher`; each async Kafka publish gets its own virtual thread

Using virtual-thread executors instead of fixed `ThreadPoolTaskExecutor` pools removes the artificial cap on concurrent async tasks (previously core 2, max 5, queue 100 per executor). Keeping the two executors separate ensures Cassandra and Kafka I/O never compete for the same threads.

Cassandra write failures are caught inside `CassandraAsyncWriter` and logged as `ERROR` — there is no caller to propagate them to once the method returns asynchronously.

**Kafka** publishes are asynchronous with retry. `PerformerService.addVideo` and `deleteVideo` call `PerformerVideoEventPublisher.publish(VideoEvent)` after the Postgres write. The publisher method is `@Async("kafkaExecutor")`, so the HTTP response is returned before the Kafka send starts. On the background thread, a `RetryTemplate` with `ExponentialBackOffPolicy` (initial 10 ms, multiplier 2.0) and `SimpleRetryPolicy` (10 attempts) wraps `kafkaTemplate.send(...).get()`. Calling `.get()` blocks the background thread until the broker acknowledges, which is the only way to surface send failures to the retry mechanism. On retry, `WARN` is logged per attempt. After all 10 attempts fail, the recovery callback logs `ERROR` with the final exception and returns — no exception propagates. If `KafkaTemplate` is absent (test profile), `publish()` returns immediately.

`@Async` and `@Retryable` cannot be stacked on the same method — `@Async` submits to a thread pool and returns a proxy immediately, so `@Retryable` on the calling thread sees no failure to retry. Using `RetryTemplate` programmatically inside the `@Async` method avoids this AOP ordering problem. No `@EnableRetry` is needed.

**Alternative async approaches (not implemented):**
- `ReactiveCassandraRepository` (`Mono`/`Flux`) — works with `.subscribe()` in a servlet app but error handling is harder and there is no clean integration with the servlet thread model.
- Full reactive stack (`spring-boot-starter-webflux` + R2DBC + `ReactiveCassandraRepository`) — non-blocking end-to-end but a significant architectural rewrite.

### Transaction conventions
All service methods are explicitly annotated — no implicit transaction boundary is relied upon:
- Read-only methods use `@Transactional(readOnly = true)` — allows connection reuse and DB-side read optimization
- Write methods use `@Transactional` — rolls back on any unchecked exception
- `AuthService.login` is `@Transactional(readOnly = true)`: it makes two DB reads (one via `authenticationManager.authenticate` → `UserDetailsServiceImpl`, one direct `userRepository.findByUsername`) and wrapping them ensures a single connection

Cassandra writes in `PerformerService` and `EventService` happen after the JPA call and are outside the Postgres transaction boundary. A Cassandra failure after Postgres commits is not rolled back — accepted limitation of dual-store without a distributed transaction coordinator.

**Three deliberate exceptions to "every service method is `@Transactional`-annotated"**, all in `TicketService`. The smaller one is `reserveAvailableTicket`: it may back off and retry (see [Ticket status state machine](#ticket-status-state-machine)), so it runs each attempt as its own short `TransactionTemplate` transaction rather than holding one connection open across the backoff sleeps. The main one is `purchaseTicket`, a saga spanning a slow external call (a REST call to the MockPay payment service, with a 120-second read timeout) and is *not* `@Transactional` itself — wrapping the whole thing in one transaction would pin a HikariCP connection and a row lock on the ticket for the call's full duration. Instead it builds a `TransactionTemplate` from an injected `PlatformTransactionManager` and runs two short transactions programmatically (`beginPayment`/`completePayment`), with no transaction open at all while the payment call is in flight. Those two methods are plain, unannotated private methods invoked via self-invocation from inside the `TransactionTemplate` lambda — `@Transactional` would silently do nothing there anyway, since self-invocation bypasses the Spring AOP proxy the annotation relies on, the same reason `@Async` requires a different bean (see above). See **Payment service integration (MockPay REST client)** and docs/payment-service-integration.md, "Why two transactions instead of one". `cancelTicket` follows the same shape for its MockPay refund: `beginCancel` validates, the refund runs with no transaction open, and `completeCancel` writes.

**Row locks in ticket transitions:** the Postgres transitions (the purchase saga and cancel; reserving and releasing are Redis holds, see reservation-holds.md) load the ticket with `SELECT ... FOR UPDATE` (`TicketRepository.findByIdForUpdate`), so the lock lives exactly as long as that method's transaction (or, in the purchase saga, each of its two `TransactionTemplate` steps). Locking is pessimistic because `Ticket` has no `@Version` column, and adding one to an existing table without a migration tool would leave it NULL on every row.

### Logging
Every controller (`com.eventmanager.controller` and `com.eventmanager.web`) and every service uses `@Slf4j`
(Lombok) with structured parameterized log statements. The two layers log at different levels by design, so a
`DEBUG`-level log captures the full HTTP-to-business-logic trace of a request while an `INFO`-level production
log only shows meaningful business events, not one entry per controller method call:

| Layer | Level | When |
|---|---|---|
| Controllers (`*Controller`, `web.Web*Controller`) | `DEBUG` | Every request handler logs on entry with its path variables/query params/key body fields (e.g. `"Received request to get event id={}"`) — a thin HTTP-boundary trace, distinct from the service layer's business-event logging below. Never logs request bodies that carry credentials (`WebTicketController.purchase` logs the ticket id, never `paymentToken`; `AuthController`/`AuthService` never log passwords). |
| Services | `INFO` | Mutation entry and success (`createEvent`/`updateEvent`/`deleteEvent`, `createVenue`/`updateVenue`/`deleteVenue`, `createPerformer`/`updatePerformer`/`deletePerformer`, `reserveTicket`/`releaseTicket`/`purchaseTicket`/`cancelTicket`, `AuthService.register`/`login`) |
| Services | `WARN` | Not-found paths before throwing `ResourceNotFoundException`, and `EventService.createEvent`'s ticketsTotal-exceeds-capacity rejection before throwing `IllegalArgumentException`. Ticket transition validation failures (wrong status, wrong owner) inside `TicketService` are *not* logged at this level — they're expected, frequent, user-facing 400/403s, not exceptional conditions; `WebTicketController` logs a `WARN` when one of these is caught and turned into a flash `errorMessage`, since that's the point closest to the actual user-visible outcome. |
| Services | `DEBUG` | Read operations (query params, result counts) |

`CassandraAsyncWriter` also uses `@Slf4j`: `DEBUG` on successful async save/delete, `ERROR` on exception (with stack trace).

Root log level is `DEBUG` for `com.eventmanager` (set in `application.yml`), so both layers' logs are visible by
default in local/dev runs; a production deployment would typically raise the root level to `INFO` to keep only
the service layer's business events.

### Monitoring
For a hands-on guide (Grafana setup, queries, dashboards, alerts, and the known double-scrape issue), see [monitoring-with-prometheus-grafana.md](monitoring-with-prometheus-grafana.md).

`spring-boot-starter-actuator` + `micrometer-registry-prometheus` add observability with no instrumentation code:

| Endpoint | Auth | What it shows |
|---|---|---|
| `GET /actuator/health` | public | Composite status: Postgres, Redis, Cassandra, disk |
| `GET /actuator/prometheus` | public | All Micrometer metrics in Prometheus text format |
| `GET /actuator/metrics` | authenticated | Individual metric lookup |
| `GET /actuator/info` | authenticated | App name/version/description + build artifact/time |

`show-details: always` and `show-components: always` in `application.yml` expose per-component health (each datastore reported individually). All metrics carry an `application=event-manager` tag.

`/actuator/health` and `/actuator/prometheus` are explicitly permitted in `SecurityConfig` so Prometheus can scrape without a token. Other actuator endpoints require authentication.

**`/actuator/info` response** — two contributors are active:

- **Env contributor** (`management.info.env.enabled: true`): surfaces `info.*` properties from `application.yml` — `info.app.name`, `info.app.version`, `info.app.description`. The `@project.name@`/`@project.version@`/`@project.description@` placeholders are resolved by Maven resource filtering (from `spring-boot-starter-parent`) at compile time.
- **Build contributor** (`management.info.build.enabled: true`): reads `META-INF/build-info.properties` generated by the `build-info` goal on `spring-boot-maven-plugin`. Includes artifact, group, version, and build timestamp. Requires a `mvn package` or `mvn spring-boot:run` pass to generate the file — not present during IDE runs that skip Maven.

Spring Boot 2.6+ disabled both contributors by default; they are explicitly re-enabled in `application.yml`.

Scrape config is in `monitoring/prometheus.yml`. Grafana dashboard **4701** (JVM Micrometer) covers HTTP request rate/latency, JVM heap, GC, and Hikari pool usage. Grafana is provisioned from `monitoring/grafana/` (Prometheus data source with uid `prometheus`, plus dashboards **4701** JVM Micrometer and **11378** Spring Boot System Monitor in an "Event Manager" folder), so it needs no manual setup. Dashboard JSON lives in `monitoring/grafana/dashboards/`; UI edits aren't saved, so export the JSON and replace the file.

**Load testing.** `loadtest/k6/` holds k6 scripts that run in Docker (no install): `browse.js`
(browsing traffic) and `reservations.js` (users reserving and optionally buying tickets), each with
smoke, load, stress, and spike profiles — e.g. `PROFILE=load ./loadtest/k6/run.sh browse.js`. All k6
traffic comes from one client IP, so the 1000 req/s rate limit applies to the whole test;
`RATE_LIMIT_ENABLED=false docker compose up -d app` turns it off. See loadtest/k6/README.md.

`management.endpoint.health.probes.enabled: true` exposes `/actuator/health/liveness` and `/actuator/health/readiness` as dedicated Kubernetes probe endpoints. Liveness checks only that the JVM/application context is alive; readiness checks datastores. Using `/actuator/health` for liveness would restart pods whenever a database is unreachable, which is wrong.

**Edge metrics toggle (`edge-metrics.enabled`):** `EdgeMetricsConfig` (`com.eventmanager.metrics`) registers a
Micrometer `MeterFilter` — the same extension point Spring Boot's own `management.metrics.enable.*` property
uses internally — that, when `edge-metrics.enabled` (`EdgeMetricsProperties`, env `EDGE_METRICS_ENABLED`,
default `true`) is `false`, denies four meters outright so they're never registered at all and disappear
entirely from `/actuator/prometheus`:

| Meter | Covers |
|---|---|
| `http.server.requests` | request rate (its count), latency percentiles (its distribution — `management.metrics.distribution.percentiles-histogram`/`percentiles` in application.yml configure 0.5/0.95/0.99 for this meter unconditionally, since that config is a no-op once the meter itself is denied), and status-code breakdown per route (its `uri`/`status`/`method`/`outcome` tags, added automatically by Spring's `WebMvcTagsProvider`) |
| `http.server.requests.active` | in-flight request concurrency — a separate `LongTaskTimer`, distinct from the completed-request timer above, discovered during manual verification (denying just `http.server.requests` left this one still present in `/actuator/prometheus` output) |
| `process.uptime` / `process.start.time` | uptime |

This exists because these four are exactly the metrics an API gateway sitting in front of this app would
naturally also emit at the edge — edge traffic metrics can move to a gateway, JVM/process-internal metrics
can't. Turning this off once a gateway owns edge metrics avoids two sources of truth for the same numbers.
**Deliberately excluded** from the deny list: `jvm.*` (heap, GC, threads), `process.cpu.usage`,
`process.files.*`, and the `hikaricp.*` connection-pool metrics — those describe this process's own internal
resource usage, have no gateway equivalent, and must stay regardless of whether a gateway is also reporting
edge traffic. Verified live: with `EDGE_METRICS_ENABLED=false`, `http_server_requests_seconds*`,
`http_server_requests_active_seconds*`, `process_uptime_seconds`, and `process_start_time_seconds` are all
absent from `/actuator/prometheus` while `jvm_memory_used_bytes`, `process_cpu_usage`, and
`hikaricp_connections_*` remain; with it unset (default `true`), all four are present and the percentile
quantiles/route tags are populated as expected.

### Kubernetes
`k8s/deployment.yml` contains three resources applied with `kubectl apply -f k8s/deployment.yml`.
The Deployment also loads the Secret `event-manager-secrets` with `envFrom`. That Secret is
deliberately **not** in the manifest: it's created outside git, and `k8s/secrets.example.yml`
documents its keys and how to create it.

| Resource | Name | Notes |
|---|---|---|
| `Secret` (not in the manifest) | `event-manager-secrets` | `DB_PASSWORD`, `REDIS_PASSWORD`, `JWT_SECRET`, `PAYMENT_SERVICE_API_KEY`, and later `PAYMENT_SERVICE_WEBHOOK_SECRET`. Pods fail with `CreateContainerConfigError` until it exists |
| `ConfigMap` | `event-manager-config` | Non-sensitive config; host names are in-cluster service names |
| `Deployment` | `event-manager` | 3 replicas; rolling update with `maxUnavailable: 0`; container exposes both `http` (8080) and `grpc` (9091) ports |
| `Service` | `event-manager-service` | `LoadBalancer` with two named ports: `http` (80 → pod 8080, REST API + web UI) and `grpc` (9091 → pod 9091, this app's own gRPC API server). Named ports are required once a `Service` exposes more than one. |

**Secrets.** Real values never go in git; a Kubernetes Secret is only base64-encoded. Until 2026-12-20
the manifest held the Secret with `JWT_SECRET` set to `application.yml`'s public dev default, so
any cluster deployed from it signed tokens with a known key. Re-applying the manifest would also
have overwritten real values with placeholders. Now:
- **Create it outside git.** Use `kubectl create secret generic ... --dry-run=client -o yaml |
  kubectl apply -f -` (dev or CI); the **External Secrets Operator** syncing from AWS Secrets
  Manager, GCP Secret Manager, Azure Key Vault or Vault (recommended for real clusters); or Sealed
  Secrets/SOPS. `k8s/secrets.example.yml` has the commands and an `ExternalSecret` example.
- **`JWT_SECRET`** is a new random value per environment (`openssl rand -hex 32`).
- **Restrict and encrypt.** Limit `get` on Secrets with RBAC, and turn on encryption at rest for
  etcd.
- **Restart after a change.** Environment variables are read at startup, so run `kubectl rollout
  restart deployment/event-manager`.

Resource sizing: 250m CPU / 512Mi memory requests; 1 CPU / 1Gi limits. Rolling update strategy keeps all 3 replicas live during a deploy (`maxUnavailable: 0`, `maxSurge: 1`).

Probes use the dedicated Spring Boot Kubernetes endpoints, both over HTTP on port 8080 (there is no separate gRPC health check — a pod failing its HTTP readiness probe is removed from load balancing for both the `http` and `grpc` Service ports together, since both come from the same container):
- **Readiness**: `/actuator/health/readiness` — checks datastores; pod removed from load balancing if unhealthy
- **Liveness**: `/actuator/health/liveness` — checks JVM only; does not restart pods on DB outage

The gRPC server binds `grpc-api.port` (default `9091`); it is not independently configured here — the `ConfigMap`/`Secret` only override the datastore/JWT settings that differ per environment, and `grpc-api.enabled`/`grpc-api.port` are left at their `application.yml` defaults. Set `GRPC_API_ENABLED`/`GRPC_API_PORT` (and, for TLS, `GRPC_API_TLS_*`/`SERVER_SSL_*`) in the `ConfigMap`/`Secret` if any need to be overridden per environment.

A plain `LoadBalancer` Service balances at the connection level (L4), which is enough for the REST API/web UI but not for gRPC's per-RPC load balancing across replicas, since HTTP/2 connection multiplexing pins a client to one backend for the life of its one long-lived connection — see docs/load-balancer-options.md for the gRPC-aware internal (headless Service + client-side `round_robin`) and external (gRPC-aware Ingress) alternatives, and its background section on `ClusterIP` vs. `LoadBalancer`.

Update the `image:` field to your registry path before applying.

### OAuth 2.0 Authorization Server + Resource Server
`spring-boot-starter-oauth2-authorization-server` is on the classpath. The app acts as both an OAuth2 Authorization Server (issues RS256 JWTs) and a Resource Server (validates them). No external auth server is needed.

**Four security filter chains** (order matters — first match wins):

| Order | Class | `securityMatcher` | Purpose |
|---|---|---|---|
| 1 | `AuthorizationServerConfig.authorizationServerSecurityFilterChain` | AS endpoints (`/oauth2/**`, `/.well-known/**`) | Issues and manages tokens; redirects browsers to `/login` |
| 2 | `AuthorizationServerConfig.formLoginSecurityFilterChain` | `/login` | Provides form login page for `authorization_code` user authentication |
| 3 | `SecurityConfig.webFilterChain` | `/ui/**` | Session-based web UI: form login, CSRF enabled, Thymeleaf pages |
| 4 | `SecurityConfig.securityFilterChain` | everything else | Stateless API: custom JWT → OAuth2 Bearer → authorization rules |

**`AuthorizationServerConfig`** — all AS beans live here:
- `JWKSource<SecurityContext>`: RSA 2048-bit key pair generated at startup. Used to sign tokens and exposed at `/oauth2/jwks`. Rotates on every restart — externalize to a persistent key store for production.
- `JwtDecoder`: wraps the JWK source; used by both the AS internally and the `@Order(4)` Resource Server chain to validate tokens.
- `AuthorizationServerSettings`: issuer = `${OAUTH2_ISSUER:http://localhost:8080}`. Sets the `iss` claim in all tokens and the `issuer` field in the OIDC discovery document.
- `RegisteredClientRepository` (in-memory): one client — `event-manager-client` / `secret` (BCrypt), grants `client_credentials` + `authorization_code` + `refresh_token`, scopes `openid read write`, redirect URI `http://localhost:8080/authorized`.
- `OAuth2TokenCustomizer<JwtEncodingContext>`: for `authorization_code` access tokens only, loads the authenticated user's `GrantedAuthority` list and adds it as a `roles` claim (e.g. `["ROLE_ADMIN"]`). `client_credentials` tokens carry only `scope` claims (no user principal exists).

**Resource Server side** (`SecurityConfig.securityFilterChain`):
- `addFilterBefore(jwtAuthenticationFilter, BearerTokenAuthenticationFilter.class)`: custom JWT filter runs first. If it succeeds (HMAC validates, UserDetails loaded), SecurityContext is set and `BearerTokenAuthenticationFilter` skips. If the token is RS256 (OAuth2), `validateToken` returns false (JJWT's `JwtException` catch-all handles algorithm mismatches) and `BearerTokenAuthenticationFilter` takes over.
- `JwtAuthenticationConverter`: maps `scope` claim → `SCOPE_*` authorities (for `client_credentials` tokens) and `roles` claim → `ROLE_*` authorities (for `authorization_code` tokens), so `@PreAuthorize("hasRole('ADMIN')")` works for both token types.

**OIDC discovery:** `GET /.well-known/openid-configuration` — returns issuer, authorization endpoint, token endpoint, JWKS URI, supported grant types, scopes, and signing algorithms. Useful for configuring external clients.

### Kafka messaging (performer video events)
`spring-kafka` + `spring-retry` are on the classpath. Kafka is optional — `KafkaTemplate` is `@Autowired(required = false)` and `KafkaAutoConfiguration` is excluded in the test profile, so the app starts and tests pass without a broker.

**Infrastructure:** `apache/kafka:3.9.0` (official Apache image) in KRaft mode (no ZooKeeper). Dual listeners: `EXTERNAL://localhost:9092` for host-to-container access, `INTERNAL://kafka:29092` for container-to-container. The `app` service connects via `KAFKA_BOOTSTRAP_SERVERS: kafka:29092`. Healthcheck uses `/opt/kafka/bin/kafka-topics.sh --list` with `start_period: 30s` — the full path is required because `/opt/kafka/bin` is not on `$PATH` in the Apache image. A fixed `CLUSTER_ID` env var is required by the Apache image for KRaft storage formatting (Bitnami generated this automatically). Env vars use `KAFKA_` prefix (e.g. `KAFKA_NODE_ID`) rather than the `KAFKA_CFG_` prefix Bitnami used.

**`VideoEvent`** — `kafka/VideoEvent.java` — Java record: `(String operation, Long performerId, Long videoId)`. `operation` is `"ADD"` or `"DELETE"`. Serialized to JSON by `JsonSerializer`.

**`PerformerVideoEventPublisher`** — `kafka/PerformerVideoEventPublisher.java`:
- Topic: `performer-video-events` (constant `TOPIC`)
- Performer ID is used as the Kafka message key so all events for a given performer land on the same partition (ordered delivery)
- `publish(VideoEvent)` is `@Async("kafkaExecutor")` — dispatched to the `kafkaExecutor` thread pool, HTTP response returns before any Kafka I/O
- Inside the background thread, a `RetryTemplate` with `ExponentialBackOffPolicy(initialInterval=10ms, multiplier=2.0)` and `SimpleRetryPolicy(maxAttempts=10)` wraps `kafkaTemplate.send(TOPIC, key, event).get()`
- `.get()` blocks the background thread until the broker ACKs or fails — this is required to make send failures visible to the retry mechanism
- On each attempt failure: `WARN` logged with attempt number, performer ID, video ID, and error message
- After all 10 attempts exhausted: recovery callback logs `ERROR` with final exception; no exception propagates
- If `KafkaTemplate` is null (test profile): returns immediately

**Retry schedule** (10ms start, 2× doubling, no cap configured):

| Attempt | Delay before attempt |
|---|---|
| 1 | — |
| 2 | 10 ms |
| 3 | 20 ms |
| 4 | 40 ms |
| 5 | 80 ms |
| 6 | 160 ms |
| 7 | 320 ms |
| 8 | 640 ms |
| 9 | 1280 ms |
| 10 | 2560 ms |

**Why `RetryTemplate` not `@Retryable`:** Stacking `@Async` and `@Retryable` on the same method is broken — `@Async` submits to a thread pool and returns a proxy immediately, so the `@Retryable` proxy on the calling thread has nothing to retry. Using `RetryTemplate` programmatically inside the already-dispatched `@Async` method avoids the AOP proxy ordering conflict. No `@EnableRetry` annotation is needed.

### Kafka consumer skeleton

**`PerformerVideoEventConsumer`** — `kafka/PerformerVideoEventConsumer.java` — skeleton consumer for the same topic:
- `@KafkaListener` on `performer-video-events`; `groupId` from `spring.kafka.consumer.group-id` (default `event-manager-consumer`)
- Receives `ConsumerRecord<String, VideoEvent>` for access to partition/offset alongside the typed payload
- Manual ack mode (`Acknowledgment ack`): `ack.acknowledge()` is called only after successful processing; on exception the offset is not committed so the broker redelivers the message
- Dispatches on `event.operation()` to `handleAdd` / `handleDelete` stubs — fill these in with the downstream integration logic (search index, CDN, notification, etc.)
- Unrecognised `operation` values are logged as `WARN` and acknowledged (treat as safe-to-skip)
- Dead-letter topic strategy is not yet implemented; a comment marks the exception path as the extension point

**Consumer config** (`application.yml` `spring.kafka.consumer`):
- `JsonDeserializer` with `spring.json.value.default.type: com.eventmanager.kafka.VideoEvent` — deserializes directly to the record type without requiring a type header in the message (the producer does not write one)
- `spring.json.trusted.packages: com.eventmanager.kafka` — required by `JsonDeserializer` to prevent arbitrary class instantiation
- `auto-offset-reset: earliest` — new consumer group starts from the beginning of the topic
- `listener.ack-mode: manual` — matches the `Acknowledgment` parameter in the listener method; Spring will not auto-commit offsets

See `docs/kafka-consumer-guide.md` for a step-by-step walkthrough of how to implement the stubs and extend this consumer.

### Cassandra dual-write (events, performers, and ticket operations) and ticket backup
`EventService` and `PerformerService` write to Postgres first (synchronous, within the JPA transaction), then fire an **async**, fire-and-forget Cassandra write via `CassandraAsyncWriter`. `TicketService.recordOperation` uses this same async pattern for `TicketOperation` rows. Tickets are written two ways: asynchronously (after commit), inserted when sold and deleted when the sale is cancelled, and **synchronously** as *backups* during event deletion — see **Tickets** below. Postgres is the source of truth; Cassandra is a secondary store with no read path yet.

**Performers**
- Entity: `cassandra/model/CassandraPerformer.java` — `@Table("performers")` with `id` as partition key; fields: `name`, `genre`, `bio`, `videoUrls` (`Set<String>` → Cassandra `SET<text>`)
- Repository: `cassandra/repository/PerformerCassandraRepository.java` — `CassandraRepository<CassandraPerformer, Long>`
- `PerformerService` calls `cassandraAsyncWriter.savePerformer()` / `deletePerformer()` after the Postgres write; `addVideo` and `deleteVideo` also call `savePerformer()` so the Cassandra `video_urls` set stays in sync

**Events**
- Entity: `cassandra/model/CassandraEvent.java` — `@Table("events")` with `id` as partition key; fields: `name`, `description`, `eventDate`, `ticketPrice`, `ticketsTotal`, `venueId`, `createdAt`, `updatedAt`. The `ManyToMany` performers relationship is not stored — it maps poorly to a Cassandra column and `CassandraPerformer` does not store event IDs either. There is no `status` column — see **Tickets** below for why the Cassandra copy is deliberately never updated to `DELETING`.
- Repository: `cassandra/repository/EventCassandraRepository.java` — `CassandraRepository<CassandraEvent, Long>`
- `EventService` calls `cassandraAsyncWriter.saveEvent()` after the Postgres write in `createEvent` and `updateEvent`; `toCassandraEntity(EventResponse)` maps the response DTO to `CassandraEvent`, deriving `venueId` from `response.getVenue().getId()`. `deleteEvent` deliberately does **not** call `cassandraAsyncWriter.deleteEvent()` — see **Tickets** below. `getNumAvailableTickets` is a read query and never writes to Cassandra.

**Tickets**
- Entity: `cassandra/model/CassandraTicket.java` — `@Table("tickets")` with `id` as partition key; fields: `eventId`, `description`, `status` (stored as plain `TEXT`, i.e. `ticket.getStatus().name()` — no Cassandra enum mapping is configured, unlike the JPA side's `@Enumerated(EnumType.STRING)`), `userId`, `datePurchased`
- Repository: `cassandra/repository/TicketCassandraRepository.java` — `CassandraRepository<CassandraTicket, Long>`
- **Sale inserts, cancel deletes** (since 2026-11-13): the table holds tickets that are currently sold. When a purchase is approved (`completePayment`), `TicketService.writeSoldTicketToCassandra` inserts the ticket's row (`SOLD`, buyer, `datePurchased`); `cancelTicket` calls `removeCancelledTicketFromCassandra`, which deletes it (the cancelled sale stays recorded in `ticket_operations`). Declined payments, reservations, and ticket creation write nothing. Both are sent from a `TransactionSynchronization.afterCommit` callback (directly when no transaction is active, as in unit tests), so a rolled-back change never reaches Cassandra, then run async via `CassandraAsyncWriter.saveTicket`/`deleteTicket` through `CassandraOperations` with `InsertOptions`/`DeleteOptions` carrying the change time as the Cassandra write timestamp **in microseconds** (`CassandraAsyncWriter.micros`; the builders' `timestamp(Instant)` truncates to milliseconds). A sale's insert and a quick cancel's delete can arrive out of order; Cassandra resolves them by timestamp, so a delete that lands first still shadows the older insert, and a later re-sale's newer insert brings the row back. Verified live: a sale inserted ticket 160031 (`SOLD`, user 3) and the cancel removed the row. Tickets sold before 2026-11-13 have no row until they're archived by an event delete.
- Tickets are **never** written to Cassandra at creation. Separately, `TicketService.backupAndDeleteAllForEvent(eventId)` writes them as an archival step run synchronously during `EventService.deleteEvent`, *before* the same tickets are deleted from Postgres. This is why it bypasses `CassandraAsyncWriter`'s fire-and-forget `@Async` pattern entirely: the delete-from-Postgres step must not run until the backup is confirmed written, which an async, exception-swallowing write can't guarantee. `TicketCassandraRepository` is field-injected into `TicketService` directly (`@Autowired(required = false)`), and any exception during the backup propagates up through `deleteEvent`'s `@Transactional` boundary, rolling back the whole delete (status change, ticket removal, event removal — nothing commits) rather than risk deleting a sold ticket with no archived copy.
- **The backup sweep only archives `SOLD` tickets** — `backupAndDeleteAllForEvent` filters the event's tickets to `status == SOLD` before calling `ticketCassandraRepository.saveAll(...)`; `AVAILABLE`/`RESERVED`/`PAYING` tickets never had a completed sale worth preserving and are skipped by the archive entirely (no Cassandra row at all, not even a stub). This filtering affects only the Cassandra write — **every** ticket for the event, regardless of status, is still deleted from Postgres in the same `ticketRepository.deleteAll(tickets)` call, since all of them must be gone before the event row itself can be removed (FK constraint).
- `Ticket.datePurchased` is carried onto `CassandraTicket` when a sold ticket is archived — see **Ticket status state machine** for when it's stamped.
- Because `deleteEvent` never calls `cassandraAsyncWriter.deleteEvent()`, the event's last Cassandra copy (synced by the most recent `createEvent`/`updateEvent` call) is left in place after the Postgres row is gone — an intentional archive, mirroring what `backupAndDeleteAllForEvent` does for its tickets.

**Ticket operations**
- Entity: `model/TicketOperation.java` — table `ticket_operations`; a flat audit-log row (`eventId`/`ticketId`/`userId` are plain `Long` foreign-key columns, not JPA associations — nothing navigates from an operation back to its ticket/event/user). Fields: `eventId`, `ticketId`, `userId`, `operation` (`TicketOperationType`: `PURCHASE`, `PAYMENT_DECLINED`, or `CANCEL`, `@Enumerated(EnumType.STRING)`; the enum also declares `PAYMENT_ERROR`, but nothing writes it today), `purchasePrice` (always the ticket's event's current `ticketPrice` at the moment of the operation), `paymentService` (fixed default `"Square"` for every row today — there's no multi-processor support, just the one payment service, MockPay), `paymentConfirmationDetails` (the payment service's real `confirmationId` for a `PURCHASE` row — or `SIMULATED-<uuid>` when `payment-service.enabled=false` — the literal string `"Payment declined"` for a `PAYMENT_DECLINED` row, or, for a `CANCEL` row, MockPay's refund id (`ref_...`), `SIMULATED-REFUND-<uuid>` when payment calls are disabled, `"Already refunded"`, or `"No refund: no MockPay payment for this purchase"` when the purchase was simulated or predates MockPay), `paymentRequestId` (nullable — the payment attempt's idempotency key; always set for `PURCHASE`/`PAYMENT_DECLINED`, always `null` for `CANCEL`), `idempotencyToken` (nullable — for `PURCHASE`/`PAYMENT_DECLINED` the outcome's token, MockPay's payment id; for `CANCEL` the MockPay payment id that was refunded, `null` when there was none), `operationDate` (`LocalDateTime.now()` at write time). See **Payment service integration (MockPay REST client)**.
- Cassandra entity: `cassandra/model/CassandraTicketOperation.java` — `@Table("ticket_operations")` with `id` as partition key (same generated id as the Postgres row), mirroring every field including `paymentRequestId`/`idempotencyToken`; `operation` stored as plain `TEXT` (like `CassandraTicket.status`, no Cassandra enum mapping).
- Repositories: `repository/TicketOperationRepository.java` (`JpaRepository<TicketOperation, Long>`, plus a derived `deleteByEventId(Long)`) and `cassandra/repository/TicketOperationCassandraRepository.java` (`CassandraRepository<CassandraTicketOperation, Long>`).
- `TicketService.recordOperation` has two overloads: `completeCancel` (the second transaction of `cancelTicket`) calls the 7-arg one directly with the refund id as `paymentConfirmationDetails` and the refunded payment id as `idempotencyToken`; a 5-arg one (`ticket, type, userId, paymentRequestId, PaymentOutcome`) used by `completePayment` for `PURCHASE`/`PAYMENT_DECLINED`, which derives `paymentConfirmationDetails` from the outcome and carries the real `paymentRequestId`/`idempotencyToken`; it delegates to the private 7-arg overload that actually builds and saves the row. Either way: saves the Postgres row synchronously, then calls `cassandraAsyncWriter.saveTicketOperation()` — async, fire-and-forget, the same as events/performers, *not* the synchronous pattern ticket backups use, since there's no delete-ordering constraint to protect here. No row is written at all when a purchase attempt's payment call itself fails (timeout/connection error) — nothing was resolved to record; the ticket is simply left `PAYING`.
- `TicketService.backupAndDeleteAllForEvent(eventId)` also calls `ticketOperationRepository.deleteByEventId(eventId)`, removing the event's operations from Postgres — unconditionally, even when the event has no tickets left. Their Cassandra copies are **never** deleted (there's no `CassandraAsyncWriter.deleteTicketOperation` method), the same archival choice `deleteEvent` makes for the event's own Cassandra copy.
- There is no read API for ticket operations today — they exist purely as an audit trail written by `purchaseTicket`/`cancelTicket`.

**`CassandraAsyncWriter`**
Holds the performer, event, and ticket-operation repositories with `@Autowired(required = false)` field injection. Each method null-checks its repository before writing, so the bean operates safely when Cassandra is excluded (test profile). Methods: `savePerformer`, `deletePerformer`, `saveEvent`, `deleteEvent`, `saveTicketOperation`, `saveTicket`, `deleteTicket` — all `@Async("cassandraExecutor")`. The ticket methods use an optional `CassandraOperations` instead of a repository, since they need per-write `InsertOptions`/`DeleteOptions` timestamps. (`deleteEvent` still exists on the writer for API completeness but `EventService` no longer calls it; there is no `deleteTicketOperation` method at all — ticket operation archives are never deleted from Cassandra.)

`spring.cassandra.schema-action: create_if_not_exists` auto-creates all four tables (`events`, `performers`, `tickets`, `ticket_operations`) on startup. The `event_manager` keyspace is created by the `cassandra-init` container in docker-compose on first `docker compose up -d`. Cassandra takes ~60 s to start; the healthcheck has `start_period: 60s`.

**Schema drift (found and fixed 2026-11-12).** `schema-action: create_if_not_exists` creates a missing
table but **never alters an existing one**. After `CassandraEvent.ticketsTotal` (renamed from
`ticketsAvailable`), `CassandraTicketOperation.paymentRequestId`/`idempotencyToken`, and
`CassandraTicket.datePurchased` were added, every insert naming those columns failed with
"Undefined column name …". Events and ticket operations stopped reaching Cassandra for weeks, logged
only as async ERRORs. Worse, the synchronous sold-ticket backup in
`TicketService.backupAndDeleteAllForEvent` threw, which rolled back the delete of any event with
sold tickets. Fixed by:
- **Adding the columns:** `ALTER TABLE ... ADD`. The old `events.tickets_available` column is left in place; extra columns are harmless.
- **Backfilling:** events and ticket operations were copied from Postgres with generated CQL `INSERT`s, which upsert by primary key.
- **Detection:** `CassandraSchemaCheck` (`com.eventmanager.cassandra.schema`) runs on `ApplicationReadyEvent`. It compares Spring Data's mapping model (each entity's table, columns, and CQL types via `CassandraConverter.getColumnTypeResolver()`) with the live table metadata. On drift, it logs one ERROR per table with a ready-to-run `ALTER TABLE ... ADD (...)` statement, sets the `cassandra.schema.missing.columns` gauge, and, if `cassandra-schema-check.fail-on-mismatch=true` (`CASSANDRA_SCHEMA_CHECK_FAIL_ON_MISMATCH`, default false), refuses to start.
- **Counting writes:** `CassandraAsyncWriter` now counts every write as `cassandra.writes{entity,operation,outcome=success|failure}`. Alert on `cassandra_writes_total{outcome="failure"}`.

Verified live: deployed against the drifted keyspace, the check reported exactly the 4 missing columns (gauge 4). After applying its statements, it passed (gauge 0), and a write showed `outcome="success"`. When adding a field to a Cassandra entity, run the logged `ALTER` (or drop and recreate the table in dev).

`@EnableJpaRepositories(basePackages = "com.eventmanager.repository")` on `EventManagerApplication` prevents Spring Data JPA from scanning the `cassandra.repository` package, avoiding multi-store conflicts.

### EventManagerClient

`com.eventmanager.client.EventManagerClient` is a `RestTemplate`-based client that covers every API endpoint. It is intended for use by other Spring applications that need to call this service programmatically. A second copy lives in the standalone `client/` Maven module, with its own DTOs and the same method set, tickets included. Unlike the in-app copy, it builds its own Jackson `ObjectMapper`, which is configured as a tolerant reader (see below).

**Construction:**

```java
// Default RestTemplate
EventManagerClient client = new EventManagerClient("http://localhost:8080");

// Inject a pre-configured RestTemplate (custom timeouts, interceptors, etc.)
EventManagerClient client = new EventManagerClient("http://localhost:8080", restTemplate);
```

**Authentication:** Call `login()` once — the returned JWT is stored internally and added as a `Bearer` token to all subsequent authenticated requests. Alternatively, call `setToken()` to inject an externally obtained token (e.g. an OAuth2 `client_credentials` token).

```java
client.login("admin", "password");   // stores JWT automatically
// or
client.setToken(oauthAccessToken);   // inject any bearer token
```

Public `GET` endpoints (read operations on events, venues, performers) send no `Authorization` header and work without calling `login()` first.

**Error handling:** 4xx responses throw `HttpClientErrorException`; 5xx responses throw `HttpServerErrorException`. Both carry the HTTP status and response body.

**The `client/` module's tolerant reader:** its `ObjectMapper` ignores unknown fields (`FAIL_ON_UNKNOWN_PROPERTIES=false`), reads unknown enum values as `null`, and writes dates as ISO-8601 strings. Before 2026-11-11 it was a bare `new ObjectMapper()`, which rejects unknown fields, so as soon as the server added `EventResponse.status`, every module call returning events failed; this was confirmed against the live app. A test-scoped `spring-boot-starter-test` and `client/src/test/.../EventManagerClientTest` (7 tests, `cd client && mvn test`) now cover the real mapper settings, including a regression test for that failure.

**Method reference:**

| Method | HTTP | Endpoint | Auth |
|---|---|---|---|
| `register(RegisterRequest)` | POST | `/api/v1/auth/register` | public |
| `login(username, password)` | POST | `/api/v1/auth/login` | public |
| `getEvents()` | GET | `/api/v1/events` | public |
| `getEventsByVenue(venueId)` | GET | `/api/v1/events?venueId=` | public |
| `getEventsBetween(start, end)` | GET | `/api/v1/events?start=&end=` | public |
| `searchEvents(venueId, performerId, start, end)` | GET | `/api/v1/events?venueId=&performerId=&start=&end=` | public — any argument may be null; the non-null ones are ANDed (both client copies: `src/main/.../client` and the `client/` module) |
| `getEvent(id)` | GET | `/api/v1/events/{id}` | public |
| `createEvent(EventRequest)` | POST | `/api/v1/events` | ADMIN |
| `updateEvent(id, UpdateEventRequest)` | PUT | `/api/v1/events/{id}` | ADMIN (both copies; the `client/` module also keeps a `@Deprecated updateEvent(id, EventRequest)` overload, which drops `ticketsTotal` via `UpdateEventRequest.from(...)`, so existing callers still compile) |
| `getNumAvailableTickets(id)` | GET | `/api/v1/events/{id}/tickets/available/count` | public |
| `deleteEvent(id)` | DELETE | `/api/v1/events/{id}` | ADMIN |
| `getVenues()` | GET | `/api/v1/venues` | public |
| `getVenuesByCity(city)` | GET | `/api/v1/venues?city=` | public |
| `getVenue(id)` | GET | `/api/v1/venues/{id}` | public |
| `createVenue(VenueDto)` | POST | `/api/v1/venues` | ADMIN |
| `updateVenue(id, VenueDto)` | PUT | `/api/v1/venues/{id}` | ADMIN |
| `deleteVenue(id)` | DELETE | `/api/v1/venues/{id}` | ADMIN |
| `getPerformers()` | GET | `/api/v1/performers` | public |
| `searchPerformersByName(name)` | GET | `/api/v1/performers?name=` | public |
| `getPerformersByGenre(genre)` | GET | `/api/v1/performers?genre=` | public |
| `getPerformer(id)` | GET | `/api/v1/performers/{id}` | public |
| `createPerformer(PerformerDto)` | POST | `/api/v1/performers` | ADMIN |
| `updatePerformer(id, PerformerDto)` | PUT | `/api/v1/performers/{id}` | ADMIN |
| `addVideo(performerId, url)` | POST | `/api/v1/performers/{id}/videos` | ADMIN |
| `deleteVideo(performerId, url)` | DELETE | `/api/v1/performers/{id}/videos` | ADMIN |
| `deletePerformer(id)` | DELETE | `/api/v1/performers/{id}` | ADMIN |
| `getTicket(id)` | GET | `/api/v1/tickets/{id}` | public |
| `getAvailableTickets(eventId, page, size)` | GET | `/api/v1/events/{id}/tickets/available?page=&size=` | public |
| `getMyTickets(page, size)` | GET | `/api/v1/tickets/me?page=&size=` | authenticated |
| `getMyTransactions(page, size)` | GET | `/api/v1/tickets/me/transactions?page=&size=` | authenticated — `PagedResponse<TicketTransactionResponse>` (both copies; the `client/` module has its own `TicketTransactionResponse`/`TicketOperationType`, with `operationDate` as `OffsetDateTime`) |
| `reserveTicket(id)` | POST | `/api/v1/tickets/{id}/reserve` | authenticated |
| `reserveAvailableTicket(eventId)` | POST | `/api/v1/events/{id}/tickets/reserve` | authenticated — the server picks the ticket; 409 (`HttpClientErrorException.Conflict`) if none is available |
| `releaseTicket(id)` | POST | `/api/v1/tickets/{id}/release` | authenticated |
| `purchaseTicket(id, paymentToken, paymentRequestId)` | POST | `/api/v1/tickets/{id}/purchase` | authenticated |
| `cancelTicket(id)` | POST | `/api/v1/tickets/{id}/cancel` | authenticated |

There is no `createTicket`/`deleteTicket` method — tickets have no external create/delete API; `createEvent`/`deleteEvent` create/remove them as a side effect. There is also no `updateTicketStatus` method — each valid transition has its own dedicated client method instead of a generic status setter. There is also no `reserveTickets(id, count)`/`releaseTickets(id, count)` method — those event-level, aggregate-counter operations were removed along with `Event.ticketsAvailable` itself; `getNumAvailableTickets(id)` is the read-only replacement, always computed live from Postgres rather than returning a stored value. List responses use `ParameterizedTypeReference` to preserve generic type information at runtime. `deleteEvent`, `deleteVenue`, and `deletePerformer` return `void` — a 204/200 with no body is a success. `getAvailableTickets` returns `PagedResponse<TicketResponse>` (also via `ParameterizedTypeReference`, since it's a generic wrapper).

### Test profile
`src/main/resources/application-test.yml` (activated by `@ActiveProfiles("test")`) swaps Postgres for H2 in-memory, sets `spring.cache.type: none` so Redis is not required, and excludes `CassandraAutoConfiguration`, `CassandraRepositoriesAutoConfiguration`, and `KafkaAutoConfiguration` so neither Cassandra nor Kafka is required during tests. It also disables the rate limiter (`rate-limit.enabled: false`) since no Redis broker runs there and `@AutoConfigureMockMvc` would otherwise route every `MockMvc` request through that filter, and disables this app's own gRPC server (`grpc-api.enabled: false`) so `mvn test` never binds a real socket — `EventManagerApiGrpcTest` overrides it back to `true` (with `grpc-api.port=0` for an OS-assigned port) for its own real-socket coverage.

### Test classes

| Class | Style | Tests | Notes |
|---|---|---|---|
| `EventManagerApplicationTests` | `@SpringBootTest` | 1 | Context load smoke test |
| `VenueServiceTest` | Mockito (`@ExtendWith(MockitoExtension.class)`) | 11 | Pure unit tests, no Spring context |
| `EventServiceTest` | Mockito (`@ExtendWith(MockitoExtension.class)`) | 17 | Pure unit tests, no Spring context |
| `EventSearchCriteriaTest` | Plain JUnit | 3 | `start` after `end` rejected; one-sided/equal bounds allowed; venue/performer-only criteria are cacheable with distinct keys |
| `EventSearchIntegrationTest` | `@SpringBootTest` + `@Transactional` (H2, rolled back per test) | 9 | Runs `searchEvents`' **real** Specification query against seeded data — see below |
| `PerformerServiceTest` | Mockito (`@ExtendWith(MockitoExtension.class)`) | 13 | Pure unit tests, no Spring context |
| `TicketServiceTest` | Mockito (`@ExtendWith(MockitoExtension.class)`) | 54 | Pure unit tests, no Spring context — see **Ticket status state machine**; cancel refunds through MockPay: refunded, already refunded, refund failure leaves it `SOLD`, simulated purchase skips the refund |
| `PaymentServiceClientTest` | Mockito (`@ExtendWith(MockitoExtension.class)`) | 14 | Mocks the generated MockPay `PaymentsApi`. Disabled → simulated `APPROVED` without calling it; enabled: the request carries cents, currency, token and `paymentRequestId` as idempotency key; `COMPLETED` → `APPROVED` with the payment id, `FAILED` and 400 → `DECLINED`, 409 and timeouts → `ERROR`; lookup by payment id; `toCents`; refunds: disabled → simulated, full refund keyed `refund-<paymentId>`, `refund_exceeds_payment` → already refunded, other 400s/404/timeout → error; `errorCode` parsing |
| `WebTicketControllerTest` | Mockito (`@ExtendWith(MockitoExtension.class)`) | 10 | Calls `WebTicketController` methods directly with a `RedirectAttributesModelMap`/`ExtendedModelMap`. Purchase: approved (`SOLD`) → `successMessage`; declined (returned normally as `AVAILABLE`) → `errorMessage` only; 502 → `errorMessage` mentioning `PAYING`; 409 → its own message. Redis down (`ReservationsUnavailableException`): reserve, release, and purchase flash `RESERVATIONS_UNAVAILABLE_MESSAGE`; `GET /me` still renders the page with that message, `ticketsUnavailable=true`, and an empty ticket page; cancel flashes success, or the refund-failure message |
| `WebEventControllerTest` | Mockito (`@ExtendWith(MockitoExtension.class)`) | 11 | Pure unit tests, no Spring context, handlers called directly. Redis outage: with `EventService.getNumAvailableTickets` throwing `ReservationsUnavailableException`, `view` still renders `events/view` with the event, the reservations-unavailable message, `ticketsUnavailable=true`, and an empty available-tickets page — see thymeleaf-web-ui.md. Also: list; view with count and page; new/edit forms carry `venues`/`allPerformers`; `editForm` maps the `EventResponse` back to an `EventRequest` (venue id, performer ids, `eventId`); create/update default null `performerIds` to empty, redirect with `successMessage`, and re-render the form (keeping `eventId` on update) on binding errors without saving; delete redirects to the list; `initBinder` parses `yyyy-MM-ddTHH:mm` and turns unparseable input into null |
| `PerformerControllerTest` | `@SpringBootTest + @AutoConfigureMockMvc` | 16 | Full context with H2; mocks `PerformerService` |
| `EventManagerClientTest` | Plain JUnit + `MockRestServiceServer` | 4 | No real server: `reserveAvailableTicket` posts to `/api/v1/events/{id}/tickets/reserve` with the bearer token, a 409 surfaces as `HttpClientErrorException.Conflict`, and `searchEvents` sends only its non-null filters. The `client/` module has its own 7 tests (see [EventManagerClient](#eventmanagerclient)) |
| `CassandraSchemaCheckTest` | Plain JUnit | 3 | `CassandraSchemaCheck.compare` (pure; the live check needs real Cassandra): missing columns → one `ALTER TABLE ... ADD (...)` per table (the real 2026-11-12 drift as fixture); extra table columns are fine; a missing table is reported |
| `ApplicationYamlStructureTest` | Plain JUnit (`YamlPropertySourceLoader`) | 1 | Asserts the real `application.yml` keeps `spring.cache`/`spring.kafka` (and the other `spring.*` sections) nested under `spring:`; guards a misplaced top-level block that once sent Kafka to `localhost:9092` with default serializers |
| `CassandraAsyncWriterTest` | Plain JUnit + `SimpleMeterRegistry` | 2 | `cassandra.writes` counts a successful and a failed (mock throws "Undefined column name …") ticket-operation save under `outcome=success`/`failure`; `saveTicket`/`deleteTicket` carry the change time as a microsecond write timestamp (a test caught `InsertOptions.timestamp(Instant)` truncating to milliseconds) |
| `CacheErrorHandlingConfigTest` | Plain Spring context (`AnnotationConfigApplicationContext`, no Boot) | 2 | Real `RedisConfig` + `CacheErrorHandlingConfig` + a `LettuceConnectionFactory` on `localhost:1` (nothing listens; 500ms timeouts): `@Cacheable` methods run on every call instead of throwing `RedisConnectionFailureException`, `@CachePut`/`@CacheEvict` don't throw, and the first failure opens the shared `RedisCircuitBreaker`; plus the handler swallowing all four error kinds. Reads the call counter via a method, not the field — the bean is a CGLIB proxy whose fields are null |
| `RedisCircuitBreakerTest` | Plain JUnit (fake `nanoTime`) | 5 | Connection failure opens the breaker; after the open period exactly one probe gets through, success closes it, a failed probe reopens it; `SerializationException` doesn't open it; `execute` returns the fallback without calling Redis while open; an open `CircuitBreakingCache` doesn't touch its delegate (miss, dropped put, value loader called directly) |
| `TicketHoldServiceTest` | Plain JUnit | 4 | `TicketHoldService` value parsing ("<userId>:<expiresAtMillis>", null for missing/malformed) and key names; with a mocked `StringRedisTemplate` that throws `RedisConnectionFailureException`, the first `getHold` throws `ReservationsUnavailableException` and opens the `RedisCircuitBreaker`, the second throws it without calling Redis. The Lua scripts need a real Redis, so they're verified live instead (see [Reservation holds (Redis)](#reservation-holds-redis)) |
| `TicketCreationIntegrationTest` | `@SpringBootTest` + `@Transactional` (H2, rolled back) | 1 | Runs `createAvailableTickets` for real so the native bulk `writeTicketDescriptions` UPDATE executes (the unit tests mock the repository): every new ticket's description is its id zero-padded to the digit count of the event's largest new id, plus " Open Seating". Clears the `EntityManager` before reading back, since the in-memory tickets keep a stale null description |
| `TicketControllerTest` | `@SpringBootTest + @AutoConfigureMockMvc` | 2 | `GET /api/v1/tickets/me/transactions`: anonymous → **401, not 403** (regression guard for the `/me/**` security matcher; mutation-checked: with an exact-`/me` matcher it fails with "expected 401 but was 403"), and an authenticated response carries `operationDate` with a `Z` offset and no "idempotency" text anywhere |
| `EventControllerTest` | `@SpringBootTest + @AutoConfigureMockMvc` | 5 | Mocks `EventService`/`TicketService`: no params → `getAllEvents`; all four params → one combined `EventSearchCriteria`; `start` after `end` → 400; malformed date / non-numeric id → 400, not 500 |
| `RateLimiterTest` | Mockito (`@ExtendWith(MockitoExtension.class)`) | 4 | Pure unit tests, no Spring context, no Redis; a real `RedisCircuitBreaker` (1-minute open period): after one `RedisConnectionFailureException` further calls fail open without calling Redis |
| `EdgeMetricsConfigTest` | Plain JUnit | 3 | Pure unit tests, no Spring context, no real `MeterRegistry` |
| `EventManagerApiGrpcTest` | `@SpringBootTest` (real socket, `grpc-api.enabled=true`/`port=0`) | 23 | Mocks `EventService`/`TicketService`/`VenueService`/`PerformerService`; real `JwtTokenProvider`-minted JWTs (`ROLE_USER` and `ROLE_ADMIN`) over a real gRPC channel — see **gRPC API server** |
| `JwtTokenProviderTest` | Plain JUnit (`ReflectionTestUtils` sets the secret/expiry) | 5 | Generate → `getUsernameFromToken` round-trips the subject; `validateToken` is false (never throws) for an expired token (negative expiry), another key's signature, a tampered payload, garbage and empty input. Mutation-checked: `validateToken` always true fails 4 of 5 |
| `JwtAuthenticationFilterTest` | Mockito | 4 | Valid `Bearer` token → `SecurityContext` holds the user with its authorities; no header, a `Basic` header, or an invalid token → context stays empty and the token provider/user lookup isn't called (or stops at `validateToken`); the chain always continues. Clears `SecurityContextHolder` after each test |
| `UserDetailsServiceImplTest` | Mockito | 2 | Found → username, encoded password and one authority named after the `Role`; missing → `UsernameNotFoundException` |
| `AuthServiceTest` | Mockito | 5 | Register stores the **encoded** password as `ROLE_USER`, authenticates and returns the JWT; duplicate username/email → `IllegalArgumentException` with no save or token; login returns the token and stored role; `BadCredentialsException` propagates with no token. No response ever contains the password |
| `AuthControllerTest` | `@SpringBootTest + @AutoConfigureMockMvc` | 6 | Mocks `AuthService`. Both endpoints work anonymously (200 + token); invalid/blank bodies → 400 without calling the service; duplicate username → 400 with the message; bad credentials → 401 via `GlobalExceptionHandler` |
| `GlobalExceptionHandlerTest` | Plain JUnit (handlers called directly) | 13 | Every handler's status and message: 404, 403 (generic "Access denied"), 409 ×2, 503, 502, 401 (generic "Invalid username or password"), 400 illegal-argument, the validation-error field map (`MethodArgumentNotValidException` over a `BeanPropertyBindingResult`), type mismatch naming the parameter and expected type plus the ISO hint for date types, and 500 without leaking the exception message |
| `RateLimitFilterTest` | Mockito (`MockHttpServletRequest`/`MockFilterChain`) | 6 | Allowed passes through; denied → 429, `Retry-After` = window seconds, JSON body, chain not called; the key is the first `X-Forwarded-For` entry trimmed (mutation-checked: dropping `.trim()` fails it), else `remoteAddr`; `/actuator/**` and `enabled=false` never call the limiter |
| `VenueControllerTest` | `@SpringBootTest + @AutoConfigureMockMvc` | 12 | Mocks `VenueService`. List with/without `?city=` and get-by-id are public; 404 with error body; create (201), update, delete (204) as ADMIN; 400 with `errors.name`/`errors.capacity` for an invalid body; 403 for `ROLE_USER`, 401 anonymous |
| `GrpcExceptionMapperTest` | Plain JUnit (one `@ParameterizedTest`) | 13 | Each exception → its `Status.Code` with the message kept (UNAUTHENTICATED, NOT_FOUND, INVALID_ARGUMENT for `NumberFormatException`, FAILED_PRECONDITION for payment-in-progress/no-tickets/`IllegalArgumentException`, UNAVAILABLE for Redis and payment); `AccessDeniedException` → PERMISSION_DENIED "Access denied"; `DateTimeParseException` → INVALID_ARGUMENT with the ISO hint (built directly: Error Prone's `AlwaysThrows` rejects parsing a bad constant); constraint violations listed as `field: message`; anything else → INTERNAL without the message |
| `GrpcValidationSupportTest` | Plain JUnit (real `ValidatorFactory`) | 2 | A valid `VenueDto` passes; an invalid one throws `ConstraintViolationException` naming every bad field |
| `GrpcCallSupportTest` | Plain JUnit (gRPC `Context.withValue(...).run`, recording `StreamObserver`) | 8 | `run` copies the caller from the gRPC `Context` into `SecurityContextHolder` and clears it afterwards (also after an exception), runs anonymously, and reports exceptions as mapped statuses; `runAuthenticated` anonymous → UNAUTHENTICATED without running the action; `runAdmin` anonymous → UNAUTHENTICATED (not PERMISSION_DENIED), `ROLE_USER` → PERMISSION_DENIED, `ROLE_ADMIN` runs |
| `JwtServerInterceptorTest` | Mockito (mock `ServerCall`, lambda `ServerCallHandler` that captures `SECURITY_CONTEXT_KEY`) | 4 | Valid bearer → the next handler sees the caller and authorities in the gRPC `Context`; no header or a `Basic` header → passes through anonymously without touching the token provider; invalid token → `call.close(UNAUTHENTICATED)` and the next handler is never reached |
| `PerformerVideoEventPublisherTest` | Mockito (`kafkaTemplate` set via `ReflectionTestUtils`; runs synchronously) | 3 | No `KafkaTemplate` (Kafka absent) → no-op; sends to `performer-video-events` keyed by performer id; a failed send is retried and the second attempt succeeds without throwing. The exhausted-retries path isn't tested (10 attempts of exponential backoff ≈ 10s) |
| `PerformerVideoEventConsumerTest` | Mockito (mock `Acknowledgment`) | 4 | ADD, DELETE and an unknown operation are all acknowledged; a failure inside the handler (a null operation) is **not**, so the message is redelivered. The handlers themselves are still TODO stubs that only log |
| `PaymentCacheServiceTest` | Mockito (mock `StringRedisTemplate`/`ValueOperations`) | 6 | Key names (`payment:request:`, `payment:idempotency-token:`) and TTLs (24h, 5min — constants in the class, not properties); finds parse the stored value or return empty; a null/blank idempotency token writes nothing |
| `CircuitBreakingCacheTest` | Plain JUnit (real `ConcurrentMapCache` delegate, real `RedisCircuitBreaker`) | 6 | The closed path: name/native cache come from the delegate; get/put/`get(key, loader)`/`putIfAbsent`/evict/`evictIfPresent`/clear all reach the delegate; a delegate `RedisConnectionFailureException` is rethrown and opens the breaker. The open path is in `RedisCircuitBreakerTest` |
| `WebVenueControllerTest` | Mockito (handlers called directly; `ExtendedModelMap`, `RedirectAttributesModelMap`, `BeanPropertyBindingResult`) | 10 | List with/without `?city=` (filter echoed as `cityFilter`), view, new/edit forms, create/update redirect with `successMessage` and re-render `venues/form` on binding errors without calling the service, delete redirects to the list. Service exceptions aren't caught here; they propagate |
| `WebPerformerControllerTest` | Mockito (same style) | 11 | List: no filter → all, `name` wins over `genre`, `genre` alone; view; create/update valid and invalid; add/remove video and delete redirect with their flash messages |
| `WebAuthControllerTest` | Plain JUnit | 4 | `loginPage`: no params → empty model, `?error` → error message, `?logout` → logged-out message; `/ui` redirects to `/ui/events` |
| `PagedResponseTest` | Plain JUnit (`PageImpl`) | 3 | `of` maps the content and copies page, size, total elements, total pages and `last`; last and empty pages are marked `last` |

**`VenueServiceTest`** covers: `getAllVenues` (list, empty), `getVenueById` (found/not found), `getVenuesByCity` (match, no match), `createVenue` (saves and returns DTO), `updateVenue` (updates all fields, throws when not found), `deleteVenue` (deletes when exists, throws when not found). Single dependency `VenueRepository`; constructor: `new VenueService(venueRepository)`.

**`EventServiceTest`** covers: `getAllEvents` (list, empty), `getEventById` (found/not found), `searchEvents` (maps repository results; passes `Sort.by("eventDate", "id")`; empty — the real query is covered by `EventSearchIntegrationTest`), `createEvent` (verifies Cassandra write, `status=AVAILABLE` on the response, and `ticketService.createAvailableTickets(event, request.ticketsTotal)` — note this is the event's own `ticketsTotal` (100 in the fixture), not venue capacity (20000); throws `IllegalArgumentException` when `ticketsTotal` exceeds venue capacity — no save/ticket/Cassandra interaction; throws when venue missing — no ticket/Cassandra interaction; throws when performer ID not in DB — no ticket interaction), `updateEvent` (updates fields and Cassandra write; asserts `ticketsTotal` on the response is unchanged regardless of the request, since `Event.ticketsTotal` has no setter; throws when event missing; throws when new venue missing), `getNumAvailableTickets` (delegates to and returns `ticketService.getNumAvailableTickets(id)`; propagates `ResourceNotFoundException` when the ticket service throws it), `deleteEvent` (sets `status=DELETING` and saves, calls `ticketService.backupAndDeleteAllForEvent`, deletes from Postgres, and verifies **no** Cassandra interaction — the event's Cassandra copy is deliberately left in place; throws when not found — no ticket/Cassandra interaction). Constructor: `new EventService(eventRepository, venueRepository, performerRepository, venueService, performerService, cassandraAsyncWriter, ticketService)`. `venueService`, `performerService`, and `ticketService` are mocked — `toDto` is stubbed wherever `toResponse` is exercised. Note: `resolvePerformers` short-circuits on an empty `Set` without calling the repository, so stubbing `findAllById(Set.of())` triggers Mockito strict-mode UnnecessaryStubbing; omit that stub when `performerIds` is empty. There are no `reserveTickets`/`releaseTickets` tests — those methods and the event-level `ticketsAvailable` counter they mutated were removed.

**`PerformerServiceTest`** covers: `getAllPerformers`, `getPerformerById` (found/not found), `searchPerformers`, `getPerformersByGenre`, `createPerformer` (verifies `cassandraAsyncWriter.savePerformer` is called), `updatePerformer` (found/not found), `deletePerformer` (found/not found). Mocks `CassandraAsyncWriter`, `VideoRepository`, and `PerformerVideoEventPublisher` directly via constructor — no `ReflectionTestUtils` needed. Constructor: `new PerformerService(performerRepository, videoRepository, cassandraAsyncWriter, videoEventPublisher)`. The "absent Cassandra/Kafka" scenarios are handled by null-check guards in `CassandraAsyncWriter` and `PerformerVideoEventPublisher` and are not tested at the service level. Repository stubs use the new video-aware method names (`findAllWithVideos`, `findByIdWithVideos`, etc.).

**`TicketServiceTest`** covers: `getTicketById` (found/not found), `getMyTickets` (returns a `PagedResponse` scoped to the authenticated caller's user id via `ticketRepository.findOwnedOrHeld` — owned in Postgres or held in Redis; clamps an oversized `size` request to 100; throws `ResourceNotFoundException` when the caller's username has no matching `User` row, with no repository query issued), `getNumAvailableTickets` (returns the count from `ticketRepository.countAvailableExcluding` — AVAILABLE minus held ids; throws `ResourceNotFoundException` when the event is missing, with no repository count query issued), `getAvailableTickets` (returns a `PagedResponse` built from the mocked `findAvailableExcluding` page; throws when event missing; clamps an oversized `size` request to 100), `reserveTicket` (places a Redis hold for the caller without writing Postgres; fails when someone else already holds it or the ticket isn't AVAILABLE; gives the hold back if the committed status changed; not-found; caller's username having no matching `User` row), `releaseTicket` (deletes the caller's hold; 403 when held by another user; 400 when not held or the hold expired; not-found), `cancelTicket` (succeeds when currently SOLD by the same caller, clears the ticket's `userId` to `null`, and records a `CANCEL` `TicketOperation` that keeps the caller's id; throws `IllegalArgumentException` when not currently SOLD — no operation recorded; throws `AccessDeniedException` when SOLD to a different user — no operation recorded; not-found — no operation recorded), `createAvailableTickets` (creates one AVAILABLE ticket with `userId = null` per unit of the event's `ticketsTotal`, captured via `ArgumentCaptor` on `ticketRepository.saveAll`). Constructor: `new TicketService(ticketRepository, eventRepository, userRepository, ticketOperationRepository, cassandraAsyncWriter, paymentServiceClient, paymentCacheService, transactionManager, reservationProperties, holdService)` — `PaymentServiceClient`, `PaymentCacheService`, `PlatformTransactionManager`, and `TicketHoldService` are plain Mockito `@Mock`s (an unstubbed hold service reads as "nothing held": empty `Optional`/set/map), while `reservationProperties` is a real `TicketReservationProperties` so a test can call `setMaxRetries(...)`. Purchase and cancel tests stub the row-locked `ticketRepository.findByIdForUpdate`; reserve, release, and `getTicketById` tests stub `findByIdWithDetails` plus the hold service (`tryHold`/`release`/`getHold`), and purchase tests stub a hold instead of a `RESERVED` row. Hold coverage: `getTicketById` checks Redis before Postgres (`InOrder`) and reports `RESERVED` + `holdExpiresAt`, ignoring a leftover hold once the ticket is `PAYING`; reserve places a hold without any `save`, fails when someone else holds it, gives the hold back if the committed status is no longer `AVAILABLE`; reserve-next excludes held ids, moves past a candidate someone else just took, fails at once when nothing unheld is available, retries/gives up per `maxRetries`; release covers released / held-by-other (403) / not-held (400); an approved purchase deletes the hold. Neither the row lock nor the Redis scripts run under `mvn test` (no Redis in the test profile); both were verified live — see [Reservation holds (Redis)](#reservation-holds-redis). As for the transactional plumbing, none of the mocks needs stubbing for it to work, since an unstubbed `PlatformTransactionManager` mock returns `null` from `getTransaction`, which `TransactionTemplate` just passes through to `beginPayment`/`completePayment` and then to `commit`/`rollback`, none of which dereference it. The reserve/release/cancel success and ownership-mismatch tests populate `SecurityContextHolder` directly with a plain `UsernamePasswordAuthenticationToken(username, null, authorities)` in a small `authenticateAs(username)` helper — no Spring context or `@WithMockUser` needed; an `@AfterEach` calls `SecurityContextHolder.clearContext()` so no state leaks between tests.

**`purchaseTicket`** (the saga — see **Ticket status state machine**): `purchaseTicket_succeedsWhenReservedBySameUserAndPaymentApproved` (mocks `PaymentServiceClient.purchaseTicket(...)` to return an `APPROVED` `PaymentOutcome`; asserts two `ticketRepository.save` calls — one from each saga transaction — that `datePurchased` is stamped on the result, and that the recorded `TicketOperation` carries the real confirmation id and idempotency token), `purchaseTicket_usesClientSuppliedPaymentRequestId`, `purchaseTicket_movesBackToAvailableWhenPaymentDeclined` (`DECLINED` outcome → `AVAILABLE`, records `PAYMENT_DECLINED`), `purchaseTicket_throwsPaymentServiceUnavailableAndLeavesTicketPayingWhenCallFails` (`ERROR` outcome → only one `save` call total, ticket stays `PAYING`, no `TicketOperation` recorded), `purchaseTicket_throws409WhenAlreadyPaying` (ticket pre-seeded as `PAYING` → `TicketPaymentInProgressException`, no repository/payment-client interaction at all), and `purchaseTicket_throwsWhenNotCurrentlyReserved`/`throwsAccessDeniedWhenReservedByDifferentUser`/`throwsWhenNotFound`. A Mockito pitfall avoided here: `beginPayment`/`completePayment` mutate and re-save the *same* mocked `Ticket` instance across both saga transactions, so an `ArgumentCaptor` on `ticketRepository.save` can't distinguish the two calls' intermediate states — only call count and the final returned `TicketResponse` are asserted.

**`backupAndDeleteAllForEvent`** is covered by `backupAndDeleteAllForEvent_backsUpOnlySoldTicketsThenDeletesAllFromPostgres` (a mixed-status fixture — one `AVAILABLE`, one `SOLD` with a stamped `datePurchased` — asserting only the `SOLD` ticket reaches `ticketCassandraRepository.saveAll(...)`, with `datePurchased` carried onto the `CassandraTicket`, while `ticketRepository.deleteAll(...)` still receives both), `backupAndDeleteAllForEvent_skipsCassandraEntirelyWhenNoTicketsAreSold` (an all-`AVAILABLE` fixture → `verifyNoInteractions(ticketCassandraRepository)`, but Postgres deletion still happens), `backupAndDeleteAllForEvent_skipsCassandraWhenRepositoryAbsent` (repository left `null`, as in the test profile, injected via `ReflectionTestUtils.setField` when present — the one place in this test suite that needs it, since `TicketCassandraRepository` is field-injected directly into `TicketService` rather than wrapped by a mockable collaborator like `CassandraAsyncWriter`), and a no-tickets case that still verifies `ticketOperationRepository.deleteByEventId(eventId)` is called regardless.

**`EventManagerApiGrpcTest`** covers, over real generated `BlockingStub`s against a real socket: a public RPC with no token; `UNAUTHENTICATED` on an authenticated RPC with no token and with a garbage token; a real `ROLE_USER` JWT succeeding and resolving the correct caller inside a mocked `TicketService.reserveTicket` call (proving the gRPC `Context`→`SecurityContextHolder` bridge survives the real async dispatch); a `ROLE_ADMIN` JWT succeeding on an admin-only RPC (`CreateVenue`, `DeletePerformer`) while the same call with a `ROLE_USER` token gets `PERMISSION_DENIED` and with no token gets `UNAUTHENTICATED`; a deliberately-blank required field on a `CreateVenueRequest` mapping to `INVALID_ARGUMENT`; a thrown `TicketPaymentInProgressException` arriving at the client as `FAILED_PRECONDITION`; `ReserveAvailableTicket` succeeding with a token, rejected without one, and mapping `NoTicketsAvailableException` to `FAILED_PRECONDITION`; and `ListEvents` passing all four filters through as one `EventSearchCriteria`, using `getAllEvents` when none is set, and rejecting a malformed `start` with `INVALID_ARGUMENT`. See **gRPC API server**.

**`EventSearchIntegrationTest`** runs the real Specification query on H2 against seeded venues, performers, and events. It covers each filter alone, venue + performer, venue + dates (previously the venue filter silently won), all four together, one-sided bounds (previously ignored), inclusive bounds, date ordering, and unknown ids returning an empty list. `performerFilterDoesNotTruncateEachEventsPerformerList` guards the classic fetch-join mistake: putting the performer predicate on the fetched `performers` join (instead of a subquery) would make each event list only the matched performer. Mutation-checked: with that naive query, exactly this test fails. The test seeds, then `flush()`es and `clear()`s the `EntityManager`, so results are reloaded from the database rather than returned as the in-memory entities.

**`PerformerControllerTest`** covers: happy-path responses, query param routing (`?name=`, `?genre=`), 400 on validation failure, 403 for `ROLE_USER` on admin endpoints, **401** for unauthenticated requests (changed from 403 when `oauth2ResourceServer` installed `BearerTokenAuthenticationEntryPoint`), 404 with error body.

**`RateLimiterTest`** covers: `isAllowed` returns `true` when the Lua script returns `1` (under limit), `false` when it returns `0` (limit exceeded), and `true` (fail-open) when `StringRedisTemplate.execute` throws, and — with a real `RedisCircuitBreaker` — that after a `RedisConnectionFailureException` further calls return `true` without calling Redis at all — no real Redis involved; the script's own return value is stubbed directly via a mocked `StringRedisTemplate`, so this tests `RateLimiter`'s Java-side contract (result interpretation, fail-open behavior) rather than the Lua script's correctness, which was instead verified live against a real Redis during development (a low `max-requests`/`window-duration` override reproducibly triggered `429`s that recovered once the window rolled).

**`EdgeMetricsConfigTest`** covers: `EdgeMetricsConfig.edgeMetricsFilter()`'s `accept(Meter.Id)` returns `DENY` for all four edge meter names (`http.server.requests`, `http.server.requests.active`, `process.uptime`, `process.start.time`) when `EdgeMetricsProperties.enabled = false`, `NEUTRAL` for the same four when `enabled = true`, and `NEUTRAL` for unrelated meters (`jvm.memory.used`, `process.cpu.usage`, `hikaricp.connections.active`) even when disabled — guarding against the filter's deny-list ever accidentally widening to catch metrics that must stay regardless of an API gateway's presence. No Spring context or real `MeterRegistry` needed — `Meter.Id` instances are constructed directly and passed to the filter.

**`@WebMvcTest` caveat:** `@EnableJpaRepositories` on `EventManagerApplication` causes `@WebMvcTest` slices to fail (JPA is forced into the context but `entityManagerFactory` isn't auto-configured by the slice). Controller tests use `@SpringBootTest + @AutoConfigureMockMvc + @ActiveProfiles("test")` instead.

**Async Cassandra/Kafka in service tests:** `@Async` is an AOP proxy feature — in a plain Mockito test with no Spring context, `CassandraAsyncWriter` and `PerformerVideoEventPublisher` methods run synchronously. This is fine: tests verify that the collaborators are called, not that they ran on a background thread. All four dependencies are constructor-injected into `PerformerService`, so `new PerformerService(performerRepository, videoRepository, cassandraAsyncWriter, videoEventPublisher)` with Mockito mocks is all that is needed — no `ReflectionTestUtils`.

**`AccessDeniedException` handling:** `GlobalExceptionHandler` has an explicit `@ExceptionHandler(AccessDeniedException.class)` returning 403. Without it, the catch-all `Exception` handler intercepts `@PreAuthorize` rejections and returns 500 instead of 403. Unauthenticated requests return **401** (not 403) because `oauth2ResourceServer` registers a `BearerTokenAuthenticationEntryPoint`; prior to adding OAuth2 support, no entry point was configured and Spring Security's default `Http403ForbiddenEntryPoint` applied.
