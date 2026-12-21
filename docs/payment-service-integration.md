# Payment Service Integration (PAYING Status)

This documents the design implemented for charging a real payment service when a ticket is
purchased, replacing the previous no-op purchase (`SOLD` with hardcoded payment details).

## The state machine gains a PAYING status

```
        reserveTicket(id)              purchaseTicket(id, token, reqId)        [payment service]
   ┌─────────────────────►┌──────────►┌──────────────►┌─────── APPROVED ─────►┌──────
   │  userId=caller         RESERVED    userId must      PAYING                  SOLD
   │                                    match             │
AVAILABLE◄──────────────────┘ releaseTicket(id)           │ DECLINED
   userId=null                clears userId               ▼
        ▲                                             AVAILABLE (userId cleared)
        └──────────────────────── cancelTicket(id) ───────┘ (from SOLD)
```

`TicketStatus` is now `AVAILABLE`, `RESERVED`, `PAYING`, `SOLD` (still no `CANCELLED`). A second
purchase attempt against a ticket already `PAYING` is rejected with 409
(`TicketPaymentInProgressException`), not the generic 400 used for every other invalid-status
case — it's a conflict with a concurrent operation on the same resource, not a precondition
failure.

## Why two transactions instead of one

A naive implementation would wrap `purchaseTicket` in one `@Transactional` method: validate, call
the payment service, then update the row — all inside one database transaction. With a
120-second payment-service timeout, that pins a HikariCP connection (and a row lock on the ticket) for up to
120 seconds per in-flight purchase; a handful of concurrent purchases would exhaust the connection
pool and stall unrelated requests.

Instead, `TicketService.purchaseTicket` runs a **saga**: two short transactions with the payment-service call
in between, with no ambient transaction open while the call is in flight:

1. **`beginPayment`** (its own transaction via `TransactionTemplate`): re-validates RESERVED +
   ownership (the same check `sell()` has always done), stamps a `paymentRequestId`, commits
   RESERVED→PAYING, and returns the ticket's purchase price so the payment call doesn't need a second
   read.
2. **The payment-service call itself** (`POST /v1/payments` to MockPay), with no transaction open.
3. **`completePayment`** (its own transaction): re-reads the ticket, commits PAYING→SOLD (APPROVED)
   or PAYING→AVAILABLE (DECLINED), and records the outcome as a `TicketOperation`.

`beginPayment`/`completePayment` are plain private methods invoked directly (self-invocation) from
inside a `TransactionTemplate.execute(...)` lambda — not `@Transactional`-annotated methods called
through the Spring AOP proxy, since self-invocation bypasses that proxy entirely. The transaction
boundary comes from the explicit `TransactionTemplate`, built from the injected
`PlatformTransactionManager`, not from an annotation. This is the standard workaround for "a few
short transactions in one method with slow I/O in between," and it's also what makes the saga
testable with plain Mockito mocks — no real `PlatformTransactionManager` is needed, since the test
only needs `getTransaction`/`commit`/`rollback` to be callable, not to do anything.

## Payment-service contract (MockPay REST API)

The payment service is **MockPay**, a local mock modelled on Square. Its OpenAPI 3.1 spec is
checked in at `api-specs/mockpay/openapi.json` (downloaded from the service's `/openapi.json`), and
`openapi-generator-maven-plugin` generates a Spring `RestClient`-based client from it on every
build; see `.claude/rules/payment-service.md` for the codegen details. Until 2026-12-20 the
contract was a gRPC `payment_service.proto` that no real service implemented; it was removed when
the client moved to MockPay.

A purchase is one call:

```http
POST /v1/payments
Authorization: Bearer <payment-service.api-key>

{ "amount_cents": 15000, "currency": "USD", "source_token": "tok_visa",
  "idempotency_key": "<paymentRequestId>" }
```

The response is a `PaymentOut` with `id` (`pay_...`), `status` (`COMPLETED` or `FAILED`) and,
for a failure, `failure_reason` (`card_declined`, `insufficient_funds`). How each response maps to
the ticket:

| MockPay response | Outcome | Ticket |
|---|---|---|
| 201, or 200 for a replay, `COMPLETED` | `APPROVED`; MockPay's payment id is the confirmation id | `SOLD` |
| 201/200 `FAILED` | `DECLINED` | `AVAILABLE` |
| 400 (e.g. `invalid_source_token`): rejected before any charge | `DECLINED` | `AVAILABLE` |
| 409 `idempotency_conflict`, 401, 404, 422, 5xx, timeout, connection error | `ERROR` | stays `PAYING`; 502 |

`PurchaseTicketRequest.paymentToken` (the DTO field on the public REST API) becomes MockPay's
`source_token`. It's always a tokenized reference to a previously vaulted payment method (MockPay's
test tokens are `tok_visa`, `tok_decline` and `tok_insufficient`). This application never sees or
forwards raw card data, so it stays out of PCI DSS scope for cardholder data.

`payment_request_id` becomes MockPay's `idempotency_key`. It's the caller's own idempotency key:
`PurchaseTicketRequest.paymentRequestId` on the REST DTO lets an external caller supply one, for
example so a client-side retry after a dropped connection doesn't risk a double charge.
`TicketService.beginPayment` generates a UUID if it's omitted. MockPay answers a repeat of the same
key and payload with the original payment (HTTP 200), and a repeat with a different payload with
409. The id is threaded through every layer: the `Ticket` row, the `TicketOperation` audit row,
both Redis caches below, and MockPay itself. So it's always the key for finding out what happened
to a given purchase attempt.

MockPay has no idempotency token of its own. The `idempotencyToken` this application stores is
MockPay's payment id, which `GET /v1/payments/{payment_id}` looks up
(`PaymentServiceClient.getPaymentStatus`). MockPay also has no field for the user or ticket, so
those appear only in this application's logs.

## Redis caching

`PaymentCacheService` maintains two independent string caches, both keyed by `paymentRequestId`:

| Key prefix | TTL | Purpose |
|---|---|---|
| `payment:request:` | 24 hours | Maps `paymentRequestId → ticketId`, written **before** the payment call goes out. Lets a reconciliation job (or support tooling) resolve a `paymentRequestId` back to its ticket without a Postgres round-trip, and remains resolvable even in the narrow window after the call returns but before `completePayment` commits. |
| `payment:idempotency-token:` | 5 minutes | Caches the outcome's idempotency token (MockPay's payment id) once the call returns. A short crash-recovery window: if this application dies between receiving an APPROVED/DECLINED response and committing `completePayment`, the token can be recovered from Redis instead of re-calling the payment service. Deliberately much shorter than the 24-hour entry — this is a crash-recovery aid, not a durable record; the durable copy is the `TicketOperation` row once `completePayment` commits. |

## What's stored where

`Ticket` gains a `paymentRequestId` column, set when `beginPayment` commits and never cleared
afterward — the most recent payment attempt (successful, declined, or stuck) stays visible on the
ticket itself, including in `TicketResponse`, so a client polling `GET /api/v1/tickets/{id}` during
a `PAYING` window has the id it needs to query the payment service directly if it wants to.

`TicketOperation` (and its Cassandra mirror `CassandraTicketOperation`) gains `paymentRequestId` and
`idempotencyToken` columns. `TicketOperationType` gains `PAYMENT_DECLINED` alongside the existing
`PURCHASE`/`CANCEL`. A `PURCHASE` row now carries the payment service's real `confirmationId`
(previously a hardcoded placeholder); a `PAYMENT_DECLINED` row carries MockPay's payment id as its idempotency token when MockPay
created a `FAILED` payment (none when it rejected the request with a 400).
No `TicketOperation` is written when the payment call itself fails (nothing was actually resolved) —
see below.

## Reconciling a stuck PAYING ticket

If the payment call fails outright (the 120-second read timeout is exceeded, the connection fails,
or MockPay answers 401, 409 or 5xx),
`PaymentServiceClient` returns an `ERROR`-status outcome rather than throwing, and
`completePayment` deliberately **does not** touch the ticket: it stays `PAYING`, and
`TicketService.purchaseTicket` throws `PaymentServiceUnavailableException` (mapped to **502**).
Auto-releasing the ticket back to `AVAILABLE` here would be unsafe: the payment may have actually
succeeded on the payment service's side even though this application never learned the outcome,
and releasing the ticket risks selling it twice.

This is intentionally left as a known gap. The `Ticket.paymentRequestId` column and
`PaymentCacheService` already identify every ticket stuck in `PAYING`, but nothing resolves them
automatically yet. With MockPay, the way to learn the outcome of an attempt whose response was lost
is to **replay it**: send `purchaseTicket` again with the same `paymentRequestId` and price. MockPay
answers with the original payment (HTTP 200) if it was created, or processes it now if it never
arrived. `getPaymentStatus` can't help here: MockPay looks payments up only by payment id, which
the lost response would have carried.

The natural next step is a periodic sweep: `ticketRepository.findByStatus(PAYING)`, filtered to
rows stale past some threshold, replays each and resolves it the way `completePayment` does today.
That's the same "durable backstop poll" shape as the `holds:pending` ZSET sweep in
`redis-reservation-holds.md`, reading from Postgres instead of a Redis ZSET. The replay needs the
original payment token, which isn't stored today, so the sweep would have to keep it, or a short
reference to it, with the `PAYING` row.

## Refunds on cancel

`cancelTicket` (SOLD→AVAILABLE) refunds the purchase through MockPay, as a saga shaped like the
purchase:

1. **`beginCancel`** (short transaction, row lock): checks the ticket is `SOLD` to the caller, and
   reads MockPay's payment id from the ticket's latest `PURCHASE` operation. It writes nothing.
2. **The refund** (`POST /v1/payments/{payment_id}/refunds`), with no transaction open. It's always
   a full refund (no amount), keyed `refund-<paymentId>`. Retrying a cancel, or two cancels racing,
   replays the same refund (HTTP 200) instead of refunding twice.
3. **`completeCancel`** (short transaction, row lock): re-checks the ticket is still `SOLD` to the
   caller, moves it to `AVAILABLE`, and records a `CANCEL` operation. The operation's confirmation
   details hold the refund id (`ref_...`), and its idempotency token holds the refunded payment id.

| Refund result | Cancel |
|---|---|
| 201, or 200 for a replay | goes ahead; the refund id is recorded |
| 400 `refund_exceeds_payment` (nothing left to refund) | goes ahead; recorded as `Already refunded` |
| 400 `payment_not_refundable`, 401, 404, 5xx, timeout, connection error | `RefundFailedException` (502); the ticket **stays `SOLD`** to the buyer, and nothing is recorded |

A purchase whose confirmation id isn't a MockPay payment id has nothing to refund: a `SIMULATED-...`
sale, or one from before MockPay. The cancel goes ahead and records
`No refund: no MockPay payment for this purchase`. With `payment-service.enabled=false`, the refund
is simulated (`SIMULATED-REFUND-<uuid>`).

Failing closed keeps the buyer's ticket if the money didn't come back. The other order (cancel, then
refund) could free the seat for resale while the buyer is still charged. The remaining gap: if the
refund succeeds but `completeCancel` then fails (a database error), the buyer is refunded but still
holds the ticket. Cancelling again replays the same refund and finishes the cancel.

Verified live on 2026-12-20: a $150.00 ticket bought with `tok_visa` and then cancelled showed
`refunded_amount_cents: 15000` on the MockPay payment, and a `CANCEL` row carried the `ref_...` id.
A second cancel returned 400.

## What's out of scope here

- **Partial refunds**: every refund is for the whole remaining amount.
- **Automatic reconciliation sweep** — described above, not implemented.
- **Webhooks**: MockPay can deliver payment and refund events to a registered endpoint. Purchases
  here are synchronous, so nothing registers one. They'd be the backstop for stuck `PAYING` tickets
  and the cancel gap; see [payment-webhooks.md](payment-webhooks.md) for the design and
  implementation spec.
- **TLS between this application and the payment service**: the client calls MockPay over plain
  HTTP on localhost, matching every other local infrastructure connection in this project
  (Postgres, Redis, Cassandra and Kafka are all unencrypted here too). A real deployment would use
  HTTPS and keep the API key in a secret store.
