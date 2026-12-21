---
paths:
  - "src/main/java/com/eventmanager/payment/**"
  - "src/main/java/com/eventmanager/service/TicketService.java"
  - "src/main/java/com/eventmanager/config/SecurityConfig.java"
  - "src/main/java/com/eventmanager/ratelimit/**"
  - "api-specs/mockpay/**"
  - "docs/payment-webhooks.md"
---

# MockPay Webhooks (planned, not implemented)

The app neither registers nor receives MockPay webhooks yet. The full design and implementation
spec is **docs/payment-webhooks.md**; read it before adding webhook support. In short:
purchase and cancel **stay synchronous** (MockPay settles inside the call), and webhooks are only
a backstop for the outcomes the app can't settle on its own: a ticket stuck `PAYING` after a
failed charge call, and a refund that succeeded but whose cancel write didn't.

Rules any implementation must follow:

- **Verify before parsing.** Check `X-MockPay-Signature` (`HMAC_SHA256(secret, "<t>.<raw body>")`)
  over the raw `byte[]` body, compare with `MessageDigest.isEqual`, and reject timestamps more than
  5 minutes off. A blank `payment-service.webhook-secret` means the endpoint returns 404; it never
  accepts unsigned events. Never log the secret or the signature header.
- **The signature is the authentication.** The endpoint is `permitAll`, not JWT-protected. Don't
  widen any other matcher to get there.
- **Process each event id once** (MockPay's replay reuses it). Record the id only after the
  ticket change commits.
- **Change tickets only through the existing saga steps, under `lockTicketOrThrow`.** Reuse
  `completePayment`/`completeCancel` rather than writing ticket state directly, so `TicketOperation`
  rows and the Cassandra sold-ticket writes stay consistent. Each step must do nothing if the
  ticket has already left the state it expects: the synchronous path and the webhook race, and
  whichever runs second must not overwrite the first.
- **Never change a ticket on an anomaly** (a completed payment with no matching `PAYING` ticket).
  Log ERROR and count it; don't guess.
- **Register the endpoint once, outside the app** (a script). Registering at startup creates a
  duplicate endpoint on every restart.
- **Answer within 3 seconds.** If handling ever gets slower, save the event and process it
  asynchronously.

When the feature is built, rewrite this file to describe what exists (see docs/payment-webhooks.md
§6 for the other docs to update).
