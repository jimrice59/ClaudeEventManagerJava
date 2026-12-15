---
paths:
  - "loadtest/**"
---

# Load Testing (k6)

`loadtest/k6/` holds Grafana k6 scripts run in Docker by `run.sh` (no local k6 needed). The
README there is the user guide (settings, profiles, thresholds, first-run results); read it
before changing a script. This rule covers what matters when editing them.

- **Layout.** `browse.js` (anonymous reads, no data changes) and `reservations.js` (logged-in
  reserve-next then release, or with `PURCHASE=true` purchase then cancel) share
  `lib/common.js`: `BASE_URL`/`API`, the `PROFILES` (smoke/load/stress/spike), `scenarioFor`,
  `intEnv`, `eventIds` and `loginUsers`. Add a profile or helper there, not in a script. A new env variable
  must also be passed through by `run.sh` (`-e VAR=...`), or it won't reach the container.
- **`run.sh`** joins the network of the `eventmanager-app` container and targets
  `http://app:8080`, so the docker compose stack must be running. `results/` is git-ignored;
  inside the container it's `/scripts/results/`.
- **Scripts depend on the REST API.** They call `/auth/login|register`, `/events` (with
  `?venueId=`/`?performerId=`), `/events/{id}`, `/events/{id}/tickets/available[/count]`,
  `/events/{id}/tickets/reserve`, `/tickets/{id}/release|purchase|cancel`, `/tickets/me`,
  `/performers[/{id}]` and `/venues`. When one of those changes path, body or status codes,
  update the scripts (and their checks) in the same commit.
- **Request names.** Requests carry a `name` tag (e.g. `GET /events/{id}`) so URLs with ids
  group into one metric; thresholds key on those tags. Renaming a tag silently drops its
  threshold, so change both together.
- **Expected non-2xx answers.** In `reservations.js`, `409` from reserve-next (nothing left to
  hold) is expected and excluded from `http_req_failed`; it's counted in `reserve_sold_out`.
  `503` (Redis down) is counted in `reserve_unavailable`. Keep new expected statuses out of the
  failure rate the same way.
- **Logins happen once, in `setup()`**, for accounts `k6-user-1..N` (registered on first use;
  password `K6_PASSWORD`). BCrypt is deliberately slow, so never log in per iteration. Tokens
  aren't refreshed and last `JWT_EXPIRATION_MS` (30 min), so every profile must stay well under
  that.
- **Rate limiter.** All k6 traffic comes from one IP, and the limit is 1000 req/s per IP (see
  rate-limiting.md). Heavier runs need `RATE_LIMIT_ENABLED=false docker compose up -d app`, or
  they fail with `429`s.
- **Never run `PURCHASE=true` against a real payment service:** every iteration charges the
  payment token. Docker compose simulates payments by default (`PAYMENT_SERVICE_ENABLED=false`,
  see payment-service-grpc.md). Purchase mode leaves `PURCHASE`/`CANCEL` transaction rows in
  Postgres and Cassandra. The default reserve/release mode only touches Redis holds, which expire
  on their own.
- **Interpreting results.** k6, the app and its databases share one machine, so compare runs
  before and after a change rather than reading absolute capacity. Watch the server side in
  Grafana during a run (monitoring.md), especially `hikaricp_connections_pending` and the
  `lettuce_command_completion_seconds` Redis timings.
