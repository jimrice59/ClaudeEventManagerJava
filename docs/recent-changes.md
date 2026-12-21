# Event Manager — Recent Changes

Notable changes from the last three months, newest month first. Each entry links to the section of
the [design document](design-document.md) that describes the current behavior in full.

**Keep it to three months:** add each new month at the top, and when adding an entry, delete any
month older than three months from the bottom. Git history (`git log -- docs/recent-changes.md`)
keeps the older ones.

## 2026-12

- **Kubernetes secrets moved out of git.** `k8s/deployment.yml` no longer contains the
  `event-manager-secrets` Secret. It held `application.yml`'s public dev `JWT_SECRET`, and
  re-applying it would have overwritten real values. Create the Secret outside git;
  `k8s/secrets.example.yml` lists its keys, now including `PAYMENT_SERVICE_API_KEY` and, for later,
  `PAYMENT_SERVICE_WEBHOOK_SECRET`, plus `kubectl` and External Secrets Operator examples. See
  [Kubernetes](design-document.md#kubernetes).
- **Spec for MockPay webhooks (not implemented).** Explains why purchases stay synchronous and
  webhooks would only settle stuck `PAYING` tickets and the cancel gap. Specifies the signed
  endpoint, deduplication, the ticket changes, and tests. See
  [payment-webhooks.md](payment-webhooks.md); `.claude/rules/payment-webhooks.md` holds the rules
  an implementation must follow.
- **Cancelling a ticket now refunds it through MockPay.** Like purchase, `cancelTicket` is now a
  saga:
  1. validate under a row lock;
  2. refund the purchase's MockPay payment in full, with no transaction open. The refund is keyed
     `refund-<paymentId>`, so a retry or a concurrent cancel can't refund twice;
  3. write the cancel.

  If the refund fails, the API returns 502 (`RefundFailedException`) and the ticket stays `SOLD`.
  Simulated purchases have nothing to refund. The `CANCEL` operation now records the refund id
  instead of a fixed placeholder. Verified live: cancelling a $150.00 ticket refunded 15000 cents
  in MockPay. See [Payment service integration](design-document.md#payment-service-integration-mockpay-rest-client).
- **The payment client now calls MockPay over REST instead of gRPC.** The OpenAPI spec is saved in
  `api-specs/mockpay/openapi.json`, and `openapi-generator-maven-plugin` (pinned to 7.12.0 for
  Spring Boot 3.2) generates the client from it on every build.
  - **How outcomes map:**
    - `COMPLETED` → `SOLD`
    - `FAILED`, or a 400 such as `invalid_source_token` → back to `AVAILABLE`
    - 409 idempotency conflict, 401, 5xx or a timeout → the ticket stays `PAYING` (502)
  - **Idempotency:** the `paymentRequestId` is MockPay's idempotency key, so a replay can't charge
    twice.
  - **Config:** `payment-service.host`/`port` are replaced by `base-url` (`PAYMENT_SERVICE_URL`),
    `api-key` (`PAYMENT_SERVICE_API_KEY`) and `currency`.
  - **Removed:** `payment_service.proto`, `PaymentGrpcConfig` and the unused `PENDING` outcome.
  - **Docker:** `PAYMENT_SERVICE_ENABLED=true docker compose up -d app` charges through MockPay on
    the host.
  - **Verified live:** `tok_visa` sold a ticket for 15000 cents; `tok_decline` and an unknown token
    returned it to `AVAILABLE`.
  - See [Payment service integration](design-document.md#payment-service-integration-mockpay-rest-client).
- **Architecture diagrams** ([architecture-diagrams.md](architecture-diagrams.md)): seven Mermaid
  diagrams showing how the app works: system context, the layers inside the app, the HTTP security
  filter chains, the ticket lifecycle, the reserve-and-purchase sequence, the write paths
  (Postgres, cache, Cassandra, Kafka) and the Docker Compose deployment.
- **Unit tests for every class with logic that had none** (200 → 335 tests): JWT and auth,
  the auth and venue endpoints, `GlobalExceptionHandler`, the rate-limit filter, the gRPC helpers
  and interceptor, Kafka, the payment cache, `CircuitBreakingCache`, the Thymeleaf controllers and
  `PagedResponse`. Pure data, wiring config and the gRPC service impls (covered end to end) are
  deliberately left out. See [Test classes](design-document.md#test-classes).
- **Grafana sets itself up.** The Prometheus data source and the JVM (4701) and Spring Boot (11378)
  dashboards are provisioned from `monitoring/grafana/` on every start, replacing the manual
  setup steps. See [Monitoring](design-document.md#monitoring).
- **`scripts/verify.sh` verifies a change before it's committed**, running only the checks the
  changed files need (`--full` for everything, `--live` to rebuild and smoke-test the app
  container). A `.githooks/pre-commit` hook runs it, and the `verify` skill tells Claude when to
  run it. See [Build & Run Commands](design-document.md#build--run-commands).
- **Redis outages no longer break reads or stall requests.** Cache errors become cache misses that
  read Postgres, and one shared `RedisCircuitBreaker` skips Redis for 5 s after a connection failure
  or timeout, for the cache, the rate limiter, and reservation holds. Reservations still fail closed
  (503), just immediately. See [Redis caching](design-document.md#redis-caching).
- **Both UIs show a Redis outage as a message, not an error page.** The Thymeleaf ticket actions and
  pages flash or render "Reservations are temporarily unavailable" (see
  [Thymeleaf web UI](design-document.md#thymeleaf-web-ui)); the React event page still shows the event, with the
  message in its tickets section (see [Frontend](design-document.md#frontend)).
- **k6 load-test scripts** in `loadtest/k6/` (browsing, and reserving/buying tickets; smoke, load,
  stress, and spike profiles). See [Monitoring](design-document.md#monitoring).
- **Java code is formatted by google-java-format** through Spotless, in both the app and the
  `client/` build: `mvn spotless:apply` formats, and `mvn verify` fails on unformatted code. See
  [Build & Run Commands](design-document.md#build--run-commands).
- **Error Prone runs on every compile** (app and `client/`). Its ERROR-level checks fail the
  build; WARNING-level ones are only printed. It needs the `jdk.compiler` exports in
  `.mvn/jvm.config`, which Maven reads automatically.
- **ArchUnit tests enforce the layering** (`ArchitectureTest`, run by `mvn test`): REST, web UI
  and gRPC go through services, which alone use the repositories.

## 2026-11 (API changes)

- `GET /api/v1/events` filters (`venueId`, new `performerId`, `start`, `end`) now **combine with
  AND**, a lone `start` or `end` works on its own, and every event list is ordered by event date.
  gRPC `ListEvents` gained the same fields. See [API endpoints](design-document.md#api-endpoints).
- New `POST /api/v1/events/{id}/tickets/reserve` (gRPC `ReserveAvailableTicket`) reserves the next
  available ticket without choosing one. See [Ticket status state machine](design-document.md#ticket-status-state-machine).
- Concurrent reserves, or purchases, of one ticket now succeed exactly once; previously all of
  them could succeed, which for purchases meant multiple charges. Purchases and cancels row-lock
  the ticket in Postgres; reserves are decided by Redis `SET NX` (see the holds item below).
- Malformed query/path values (`?start=June-1st`, `/events/abc`) return **400** instead of 500, and
  `start` after `end` returns 400. See [Exception handling](design-document.md#exception-handling).
- **Reservations are now Redis holds that expire on their own** (default 10 minutes). A held ticket
  stays `AVAILABLE` in Postgres. `GET /api/v1/tickets/{id}` checks Redis first and reports
  `RESERVED` with `holdExpiresAt`, and Redis outages return 503. See
  [Reservation holds (Redis)](design-document.md#reservation-holds-redis).
- `PAYMENT_SERVICE_ENABLED=false` simulates approved payments (the docker-compose default). See
  [Payment service integration](design-document.md#payment-service-integration-mockpay-rest-client).
