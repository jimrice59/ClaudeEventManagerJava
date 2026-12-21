# MockPay Webhooks: Design and Implementation Spec

**Status: not implemented (spec only, written 2026-12-20).** Nothing in the app registers or
receives MockPay webhooks today. This document explains how webhooks would fit, and specifies the
change precisely enough to build later. `.claude/rules/payment-webhooks.md` lists the rules any
implementation must keep.

Related: [payment-service-integration.md](payment-service-integration.md) (the payment flow
today), `api-specs/mockpay/openapi.json` (MockPay's API, including its `webhooks` section).

## 1. Purchases stay synchronous

MockPay settles a payment within the `POST /v1/payments` call itself: the response already says
`COMPLETED` or `FAILED`. Refunds work the same way. Its webhooks (`payment.completed`,
`payment.failed`, `refund.completed`) report a result after it has happened. They don't replace
the call's response.

So purchase and cancel stay synchronous. Webhooks are a **reconciliation backstop** for the cases
where the call's response never reached the app.

### Why not make the purchase fully asynchronous?

A fully asynchronous purchase would work like this: `POST /purchase` returns `202` with the ticket
`PAYING`, the client polls `GET /tickets/{id}` or gets a push notification, and only the webhook
completes the sale. With MockPay, that adds polling, a new UI state and a timeout sweep, and
gains nothing: MockPay answers in milliseconds.

It becomes worthwhile only with a processor that can't decide during the request: 3-D Secure
challenges, bank transfers, or manual review. Even then, the event handler specified below is the
part that does the work. Building it first doesn't block switching to an asynchronous purchase
later.

## 2. What webhooks would fix

Today two outcomes can't be resolved by the app on its own:

| Case | Today | With webhooks |
|---|---|---|
| **Purchase left `PAYING`.** The charge call timed out or the connection dropped (`PaymentOutcomeStatus.ERROR`), so the client got 502 and the app doesn't know whether the card was charged | Reconciled by hand (payment-service-integration.md, "Reconciling a stuck PAYING ticket") | `payment.completed` moves the ticket to `SOLD`; `payment.failed` moves it to `AVAILABLE` |
| **Cancel gap.** The refund succeeded but `completeCancel` then failed (a database error), so the buyer is refunded and still holds the ticket | The buyer must cancel again, which replays the same refund and finishes the cancel | `refund.completed` finishes the cancel |

MockPay sends these events even when its HTTP response to the app was lost.

## 3. MockPay's webhook contract (from the spec)

- **Registration:** `POST /v1/webhooks/endpoints {url}` returns `{id: "wh_...", url, secret:
  "whsec_...", is_active, created_at}`. The secret is shown only in this response. `GET
  /v1/webhooks/endpoints` lists the endpoints.
- **Delivery:** `POST <url>` with `Content-Type: application/json` and these headers:
  - `X-MockPay-Event-Id: evt_...` (the same value as the body's `id`)
  - `X-MockPay-Event-Type: payment.completed | payment.failed | refund.completed`
  - `X-MockPay-Signature: t=<unix_ts>,v1=<hex>`, where
    `hex = HMAC_SHA256(secret, "<t>.<raw body>")`
- **Bodies:**
  - `PaymentEvent {id, type, created_at, data: PaymentOut}`. `PaymentOut` carries `id`
    (`pay_...`), `status`, `idempotency_key`, `amount_cents` and `refunded_amount_cents`.
  - `RefundEvent {id, type, created_at, data: RefundEventData}`. `RefundEventData` carries `id`
    (`ref_...`), `payment_id`, `amount_cents`, `idempotency_key` and `payment` (the payment after
    the refund).
- **Acknowledgement:** any 2xx within **3 seconds**. Anything else, or a timeout, is logged as a
  failed delivery.
- **Recovery:** `GET /v1/webhooks/deliveries` lists deliveries with their response status.
  `POST /v1/webhooks/deliveries/{id}/replay` re-sends one with the **same event id**.
- `POST /webhook-sink` on MockPay itself is an unauthenticated test receiver, useful to look at
  payloads.

## 4. Specification

### 4.1 Registration (one-time setup, not at startup)

Register the endpoint once, with a script or a manual call, for example
`scripts/register-mockpay-webhook.sh`:

```bash
curl -s -X POST http://127.0.0.1:8000/v1/webhooks/endpoints \
  -H "Authorization: Bearer $PAYMENT_SERVICE_API_KEY" -H 'Content-Type: application/json' \
  -d '{"url":"http://127.0.0.1:8080/api/v1/webhooks/mockpay"}'
```

- Don't register from the app at startup. Each call creates another endpoint, so every restart
  would add a duplicate delivery of every event.
- The URL uses `127.0.0.1:8080` because MockPay runs on the host and docker compose publishes the
  app's port 8080. Through Traefik, use port 80 instead.
- Store the returned secret as a new property, `payment-service.webhook-secret`
  (`PAYMENT_SERVICE_WEBHOOK_SECRET`).
  - No default in `application.yml`, like `api-key`.
  - Pass it through in `docker-compose.yml`.
  - Never log it.
- **On Kubernetes,** it goes in the `event-manager-secrets` Secret, which the Deployment already
  loads with `envFrom`, as `PAYMENT_SERVICE_WEBHOOK_SECRET`. Fill that Secret from a secret store
  (External Secrets Operator, or `kubectl create secret` from CI), never from git; see
  `k8s/secrets.example.yml`.
  - The secret is shown only once, at registration, so the registration script should write it
    straight into the secret store and not print it.
  - Each cluster that receives webhooks registers its own endpoint and gets its own secret.
- **Rotation:** register a new endpoint, or roll the secret, then update the Secret and run
  `kubectl rollout restart deployment/event-manager`. To avoid rejecting deliveries signed with
  the old secret during the switch, make the property a list and accept a signature that matches
  any entry. Remove the old secret once its deliveries have drained.

### 4.2 The receiving endpoint

`POST /api/v1/webhooks/mockpay`, in a new controller (for example
`com.eventmanager.payment.webhook.MockPayWebhookController`), calling a service such as
`PaymentWebhookService`.

| Concern | Requirement |
|---|---|
| **Security chain** | `permitAll` in `SecurityConfig`'s API chain. The HMAC signature, not a JWT, authenticates the caller. The API chain is stateless with CSRF disabled, so nothing else changes |
| **Rate limiting** | Exempt the path from `RateLimitFilter`, or give it its own limit. Bursts of replays come from one IP |
| **Raw body** | Accept the body as `byte[]` and verify **before** parsing JSON. Re-serialized JSON won't match the signature |
| **Signature** | Parse `t` and `v1`. Compute `HMAC_SHA256(secret, t + "." + rawBody)` as lowercase hex. Compare with `MessageDigest.isEqual` (constant time). Reject if `|now - t|` > 5 minutes. Failure → **401** with no detail, logged at WARN without the header value |
| **Disabled / no secret** | If `payment-service.webhook-secret` is blank, return **404**, so an unconfigured app never accepts unsigned events |
| **Deduplication** | Record each `X-MockPay-Event-Id` once: Redis `SET webhook:mockpay:event:<id> 1 NX EX 7d`, or a Postgres table with a unique key. A repeat returns **200** and does nothing. Replays reuse the event id, so this is required, not optional. Record the id only **after** successful processing, or a crash mid-handling loses the event |
| **Deadline** | Respond within 3 s. The handling below is one short row-locked transaction, so do it inline. If it ever gets slower, save the event, return 200, and process it asynchronously (Kafka is available) |
| **Unknown event type** | Return 200 and log at INFO, so MockPay doesn't retry it forever |
| **Processing failure** | Return 500 so MockPay records a failed delivery that can be replayed |

### 4.3 Matching events to tickets

| Event | Lookup |
|---|---|
| `payment.*` | `data.idempotency_key` is the app's `paymentRequestId` (sent as MockPay's idempotency key; see `PaymentServiceClient.purchaseTicket`), so look up `tickets.payment_request_id` (new `TicketRepository.findByPaymentRequestId`, locked) |
| `refund.completed` | `data.idempotency_key` is `refund-<paymentId>` (`PaymentServiceClient.refundIdempotencyKey`), and `data.payment_id` is the `pay_...` id. Find the ticket through the latest `PURCHASE` `TicketOperation` whose `paymentConfirmationDetails` equals `data.payment_id` |

### 4.4 State changes (under `lockTicketOrThrow`, one transaction)

| Event | Ticket state | Action |
|---|---|---|
| `payment.completed` | `PAYING` | → `SOLD`, stamp `datePurchased`, record `PURCHASE` with `pay_...` as confirmation id and token, insert the Cassandra sold-ticket row. This is exactly what `completePayment(APPROVED)` does, so reuse it |
| `payment.failed` | `PAYING` | → `AVAILABLE`, clear `userId`, record `PAYMENT_DECLINED`, as `completePayment(DECLINED)` does |
| either | `SOLD` or `AVAILABLE`, and already recorded for this `paymentRequestId` | do nothing; the synchronous path got there first |
| `payment.completed` | no ticket, or a ticket that isn't `PAYING` and has no `PURCHASE` for this payment | **anomaly**: someone was charged without a sale. Log ERROR, increment the metric, and don't change the ticket. An automatic refund is a later option |
| `refund.completed` | `SOLD` to the payment's buyer, and no `CANCEL` recorded for that payment | finish the cancel: → `AVAILABLE`, clear `userId`, record `CANCEL` with the refund id, delete the Cassandra row. Reuse `completeCancel` |
| `refund.completed` | already `AVAILABLE`, or `CANCEL` already recorded | do nothing |

**Required change to the existing code:** `completePayment` currently assumes the ticket is still
`PAYING`. It must re-check that under the row lock and do nothing if it isn't. Otherwise a late
synchronous response could overwrite what a webhook already wrote, or the reverse. `completeCancel`
already re-validates (`SOLD` and owner).

### 4.5 Fallback for missed webhooks

If the app is down, deliveries fail. Add one of these (a sweep job is the simpler choice):

- A `@Scheduled` job that finds tickets `PAYING` for longer than a few minutes and resolves each
  with `PaymentServiceClient.getPaymentStatus(paymentId)`.
  - That needs the payment id, which a timed-out call never got, and MockPay can't look a
    payment up by idempotency key. The alternative is to re-send `POST /v1/payments` with the
    same `paymentRequestId` and payload. If MockPay created the payment, the replay returns it
    unchanged. **If MockPay never received the first call, the replay charges now.** That
    completes the purchase the buyer asked for, but minutes late. Decide that trade-off
    explicitly, or release such tickets after a longer timeout instead.
- A job that lists `GET /v1/webhooks/deliveries`, filters for failures, and replays them.

### 4.6 Observability

- Counter `payment.webhooks{type, outcome=applied|duplicate|ignored|anomaly|rejected}`.
- Alert on `outcome="anomaly"` (charged without a sale) and on a run of `rejected` (wrong secret
  or an attack).

## 5. Tests to write

- **Signature verifier (unit):**
  - a valid signature built with the documented formula;
  - a wrong secret, a tampered body, a stale `t`, and a malformed header are each rejected.
- **Webhook service (unit, mocks as in `TicketServiceTest`):**
  - one test per row of §4.4;
  - a duplicate event id is a no-op;
  - an unknown type returns 200;
  - a processing failure isn't recorded as handled.
- **Controller (MockMvc):**
  - reachable without a JWT;
  - 401 on a bad signature;
  - 404 when no secret is configured;
  - the raw body is what's verified.
- **`TicketServiceTest`:** `completePayment` does nothing when the ticket is no longer `PAYING`.
- **Live check against MockPay:**
  1. Register the endpoint.
  2. Buy with `tok_visa`, `tok_decline`, then cancel.
  3. Check `GET /v1/webhooks/deliveries` shows 200s.
  4. Replay one delivery and confirm nothing changes.
  5. Simulate a stuck ticket: set it `PAYING` with a known `payment_request_id`, then replay its
     `payment.completed` event and watch it become `SOLD`.

## 6. Docs to update when it's built

- `.claude/rules/payment-webhooks.md`: change it from "planned" to a description of what was
  built.
- `payment-service.md`.
- `architecture-overview.md`: the endpoint table and the request flow.
- `authorization-model.md`: the new `permitAll` path.
- `rate-limiting.md`, if the path is exempt.
- `ticket-status-state-machine.md`: webhook-driven `PAYING` → `SOLD`/`AVAILABLE` and
  `SOLD` → `AVAILABLE`.
- `docs/payment-service-integration.md`: replace "Reconciling a stuck PAYING ticket" and the
  webhooks bullet in "What's out of scope here".
- `docs/design-document.md`.
- `docs/recent-changes.md`.
