---
paths:
  - "api-specs/mockpay/**"
  - "src/main/java/com/eventmanager/payment/**"
  - "src/main/java/com/eventmanager/config/MockPayClientConfig.java"
  - "src/main/java/com/eventmanager/exception/TicketPaymentInProgressException.java"
  - "src/main/java/com/eventmanager/exception/PaymentServiceUnavailableException.java"
  - "src/main/java/com/eventmanager/exception/RefundFailedException.java"
---

# Payment Service Client (MockPay, REST)

Ticket purchases are charged through **MockPay**, a local mock payment service modelled on Square,
over REST. See docs/payment-service-integration.md for the full design and
ticket-status-state-machine.md for where the call sits in the purchase saga. (This application's
own gRPC server on port 9091 is unrelated; see grpc-api-server.md.)

## The spec and codegen

- **The contract** is `api-specs/mockpay/openapi.json` (OpenAPI 3.1), downloaded from the running
  service's `/openapi.json`. To pick up a new version, download it again over the file and rebuild:
  `curl -sf -o api-specs/mockpay/openapi.json http://127.0.0.1:8000/openapi.json`.
- **Generated code:** `openapi-generator-maven-plugin` (generator `java`, library `restclient`,
  i.e. Spring's `RestClient`) runs on every build and writes into
  `target/generated-sources/openapi`. Nothing generated is checked in. The packages are:
  - `com.eventmanager.payment.mockpay.api`: `PaymentsApi` and the other API classes
  - `com.eventmanager.payment.mockpay.model`: `PaymentCreate`, `PaymentOut`, `ErrorOut` and the
    other models
  - `com.eventmanager.payment.mockpay.invoker`: `ApiClient` and the auth classes
- **Generator version:** pinned to **7.12.0**. Newer releases generate code for Spring 6.2 and
  Jackson 2.18+ (`HttpHeaders.headerSet`, `JavaTimeFeature`), and Spring Boot 3.2 doesn't have
  those. Error Prone skips the generated code (`-XepExcludedPaths`), and Spotless doesn't touch it.
- **The Dockerfile** copies `api-specs/` into the build stage. Without it the image build fails,
  because the plugin can't find the spec.
- **Generated method names** are long, because the spec has no `operationId`s:
  `createPaymentV1PaymentsPost`, `getPaymentV1PaymentsPaymentIdGet`. Only `PaymentServiceClient`
  calls them.
- `com.eventmanager.payment.mockpay.model.PaymentCreate` (generated) is not the REST API's
  `com.eventmanager.dto.PurchaseTicketRequest`.

## Classes

- **`MockPayClientConfig`** (`com.eventmanager.config`) builds one `ApiClient` bean, shared by the
  `PaymentsApi` and `RefundsApi` beans:
  - a `RestClient` on a `SimpleClientHttpRequestFactory`, with connect timeout =
    `connectTimeout` and read timeout = `deadline`;
  - the generator's `ObjectMapper`;
  - the base path, and the API key as a Bearer token.

  Creating it opens no connection, so the app and the test profile start without MockPay running.
- **`PaymentServiceProperties`** (`payment-service.*`):

  | Property | Env var | Default |
  |---|---|---|
  | `enabled` | `PAYMENT_SERVICE_ENABLED` | `true` |
  | `base-url` | `PAYMENT_SERVICE_URL` | `http://localhost:8000` |
  | `api-key` | `PAYMENT_SERVICE_API_KEY` | none (MockPay's local test key is `sk_test_demo`) |
  | `currency` | `PAYMENT_SERVICE_CURRENCY` | `USD` |
  | `deadline` | `PAYMENT_SERVICE_DEADLINE` | `120s` (read timeout) |
  | `connect-timeout` | `PAYMENT_SERVICE_CONNECT_TIMEOUT` | `5s` |

  A startup `WARN` is logged if payments are enabled with no API key: every purchase would get a
  401 and be left `PAYING`.
- **`PaymentServiceClient`** (`com.eventmanager.payment`) is the only class that uses the
  generated code.

  `purchaseTicket(paymentRequestId, userId, paymentToken, ticketId, purchasePrice)` sends
  `POST /v1/payments` with:
  - `amount_cents` = price × 100, exact (`ticket_price` has scale 2);
  - `currency` from the properties;
  - `source_token` = `paymentToken`;
  - `idempotency_key` = `paymentRequestId`. Retrying with the same id and payload returns the
    original payment (200) instead of charging again.

  MockPay has no field for the user or ticket, so they appear only in the log line.

  Outcomes (verified against a running MockPay 2026-12-20):

  | MockPay response | Outcome | Ticket |
  |---|---|---|
  | 201/200 `COMPLETED` | `APPROVED`, confirmation id and idempotency token = MockPay's payment id (`pay_...`) | `SOLD` |
  | 201/200 `FAILED` (`tok_decline` → `card_declined`, `tok_insufficient` → `insufficient_funds`) | `DECLINED`, token = payment id | `AVAILABLE` |
  | 400 (`invalid_source_token`) | `DECLINED`, no ids: rejected before any charge | `AVAILABLE` |
  | 409 `idempotency_conflict`, 401, 404, 422, 5xx, timeout, connection failure | `ERROR` | stays `PAYING`, 502 |

  409 is an `ERROR`, not a decline, because an earlier request with that key may already have
  charged. `getPaymentStatus(paymentId)` is `GET /v1/payments/{payment_id}`, looked up by
  MockPay's **payment id**: MockPay can't look a payment up by idempotency key. It isn't called
  from anywhere yet.
- **`refundPayment(paymentId, ticketId)`** (used by `cancelTicket`) sends `POST
  /v1/payments/{payment_id}/refunds` with no amount (a full refund) and idempotency key
  `refund-<paymentId>`, so a retried cancel replays the same refund instead of refunding twice:

  | MockPay response | `RefundOutcome` | Cancel |
  |---|---|---|
  | 201, or 200 for a replay | `REFUNDED` (`ref_...` id) | goes ahead |
  | 400 `refund_exceeds_payment` | `ALREADY_REFUNDED` | goes ahead |
  | other 400s (`payment_not_refundable`), 401, 404, 5xx, timeout | `ERROR` | `RefundFailedException` (502), ticket stays `SOLD` |

  The error code is read from the `ErrorOut` body (`errorCode`). A purchase with no `pay_...` id
  (simulated, or from before MockPay) has nothing to refund, and `refundPayment` isn't called. See
  docs/payment-service-integration.md, "Refunds on cancel".
- **`enabled=false`** (docker compose's default): both methods return a simulated `APPROVED`
  (`SIMULATED-<uuid>` confirmation id, token = `paymentRequestId`) without calling MockPay, and
  `refundPayment` returns a simulated `REFUNDED` (`SIMULATED-REFUND-<uuid>`). The
  saga still runs normally, so simulated sales show up in `ticket_operations`:
  `SELECT * FROM ticket_operations WHERE payment_confirmation_details LIKE 'SIMULATED-%'`.
  **Dev/demo only.**
- **`PaymentOutcome`/`PaymentOutcomeStatus`** (`APPROVED`, `DECLINED`, `ERROR`) and **`RefundOutcome`**
  (`REFUNDED`, `ALREADY_REFUNDED`, `ERROR`) are the app's own types, so nothing else depends on generated classes. `PENDING` was removed with the gRPC client:
  MockPay never returns it, and nothing handled it.
- **`PaymentCacheService`:** see docs/payment-service-integration.md, "Redis caching".
- **`TicketPaymentInProgressException`** (409), **`PaymentServiceUnavailableException`** (502) and
  **`RefundFailedException`** (502, cancel only), in `com.eventmanager.exception`.

**Webhooks** are not used yet; the plan is in docs/payment-webhooks.md and payment-webhooks.md.

## Running against MockPay

MockPay listens on `127.0.0.1:8000`. Test tokens: `tok_visa` (approved), `tok_decline`,
`tok_insufficient`.

- **Local:** `PAYMENT_SERVICE_API_KEY=sk_test_demo mvn spring-boot:run`.
- **Docker:** `PAYMENT_SERVICE_ENABLED=true docker compose up -d app`. Compose points the app at
  `http://host.docker.internal:8000` with `sk_test_demo`, and the app service has an `extra_hosts`
  `host-gateway` entry so this also works on Linux.

## Testing

`PaymentServiceClientTest` (14, Mockito) mocks the generated `PaymentsApi` and `RefundsApi` and
covers:
- the disabled toggle;
- the request fields (cents, currency, token, idempotency key);
- `COMPLETED`, `FAILED`, 400, 409 and timeout mapping;
- the lookup by payment id;
- refunds: simulated when disabled, the full-refund request and its key, already refunded, and
  errors; `errorCode` parsing;
- `toCents`.

The live path was checked by buying tickets through the app in docker against a running MockPay:
- `tok_visa` → `SOLD`, with a `PURCHASE` row carrying `pay_...`, and MockPay shows 15000 cents for a
  $150.00 ticket;
- `tok_decline` and `tok_bogus` → `AVAILABLE`, with a `PAYMENT_DECLINED` row.

No automated test calls a real MockPay.
