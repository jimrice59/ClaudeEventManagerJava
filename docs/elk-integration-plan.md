# Plan: integrate the app with an ELK stack

**Status:** not started. Saved 2026-12-15 for later. Background on ELK and why structured logs
matter: [elk-efk-stack.md](elk-efk-stack.md).

## Context

Logs today are plain SLF4J text on the console and, in docker compose, in `./logs/app.log`.
`docs/elk-efk-stack.md` explains why ELK is only useful with structured (JSON) logs and a
per-request correlation ID, and the project has neither. The aim: the app writes JSON logs with a
request ID, and an opt-in Elasticsearch + Logstash + Kibana stack in docker compose ingests them.
Kibana then opens with a ready-made data view, so you can search, for example, all WARN lines from
`TicketService` for one request.

Decisions (defaults; can be changed):
- **Opt-in compose profile `elk`.** ELK needs about 2–2.5 GB of RAM, and Docker has 8 GB shared
  with Cassandra, Kafka and the rest. Plain `docker compose up -d` stays as it is.
- **Logstash tails a JSON log file.** The app doesn't send to Logstash over the network, so it
  never depends on Logstash being up, and there's no Filebeat to run.
- **Console output stays human-readable,** and `./logs/app.log` stays as text. The JSON goes to a
  second file, `./logs/app.json`.
- **Elasticsearch runs as a single dev node with security turned off,** stated clearly as dev only.

## Application changes

1. **pom.xml:**
   - `net.logstash.logback:logstash-logback-encoder` (pin the latest version that works with
     Logback 1.4 / Spring Boot 3.2).
   - `org.codehaus.janino:janino`, for Logback `<if>` conditions; the version comes from the
     Spring Boot BOM.
   - Spring Boot 3.2 has no built-in structured logging (that arrived in 3.4).
2. **New `src/main/resources/logback-spring.xml`:**
   - Include Spring Boot's `defaults.xml` and `console-appender.xml`, so the console is unchanged.
   - Text file appender (Boot's `file-appender.xml`) only `if isDefined("LOG_FILE")`. This keeps
     today's behavior, where local runs and tests write no file.
   - JSON rolling file appender with `LogstashEncoder`, only `if isDefined("LOG_JSON_FILE")`. It
     honors the same `LOGBACK_ROLLINGPOLICY_MAX_FILE_SIZE` / `MAX_HISTORY` values, and adds the
     custom fields `service=event-manager`. MDC keys come through automatically.
   - Keep the existing `logging.level` settings in application.yml.
3. **New `RequestIdFilter`** in `com.eventmanager.logging`:
   - A `OncePerRequestFilter` that takes `X-Request-Id` from the request if it's a sane value,
     otherwise generates a UUID.
   - Puts it in MDC as `requestId`, echoes it in the response header, and clears MDC in `finally`.
   - Registered in a new `LoggingConfig` the same way `RateLimitConfig` registers its filter
     (`FilterRegistrationBean`, not `@Component`), at `Ordered.HIGHEST_PRECEDENCE`. Rate-limit
     registration moves to `HIGHEST_PRECEDENCE + 1`, so 429 lines carry the ID too.
   - Also put `userId` in MDC once authenticated? Keep it out for now: it needs a hook after the
     security chain. Note it as a possible next step.
4. **MDC across `@Async`:** wrap `cassandraExecutor` and `kafkaExecutor` in
   `config/AsyncConfig.java` with a small MDC-copying executor, so Cassandra and Kafka log lines
   keep the request ID (`MdcPropagatingExecutor` in `com.eventmanager.logging`).
5. **gRPC request IDs are out of scope.** MDC doesn't follow gRPC's thread hops without more
   work; noted in the docs as a follow-up.

## docker compose and monitoring files

- **The `app` service** gets
  `LOGGING_JSON_FILE_NAME`→`LOG_JSON_FILE: ${APP_LOG_JSON_FILE-/var/log/event-manager/app.json}`.
  Set it as an environment variable that Logback reads; empty turns it off. The existing
  `./logs` mount is reused.
- **New services, all `profiles: ["elk"]`,** with images pinned to one 8.x version (check the tag
  exists before committing):
  - `elasticsearch`: `discovery.type=single-node`, `xpack.security.enabled=false`,
    `ES_JAVA_OPTS=-Xms512m -Xmx512m`, port 9200, volume `elasticsearch_data`, and a healthcheck on
    `_cluster/health`.
  - `logstash`:
    - Pipeline `monitoring/logstash/pipeline/event-manager.conf`: `file` input on
      `/var/log/event-manager/app.json*` with `codec => json` and a sincedb kept in volume
      `logstash_data`, output to `elasticsearch` with `data_stream` or index
      `event-manager-logs-%{+YYYY.MM.dd}`.
    - Mounts `./logs` read-only. `LS_JAVA_OPTS=-Xms256m -Xmx256m`.
    - Depends on elasticsearch being healthy.
  - `kibana`: port 5601, `ELASTICSEARCH_HOSTS=http://elasticsearch:9200`, depends on
    elasticsearch being healthy.
  - `elk-setup`: a one-shot curl container, like the existing `cassandra-init` pattern, running
    `monitoring/elk/setup.sh`. It creates:
    - an ILM policy that deletes after 7 days;
    - an index template for `event-manager-logs-*` that maps `requestId`, `level`, `logger_name`
      as keywords;
    - a Kibana data view `event-manager-logs-*`, waiting for Kibana to be ready.
- Run with `docker compose --profile elk up -d` (combinable with `--profile traefik`).

## Tests

- **`RequestIdFilterTest`** (unit, MockMvc or a mock filter chain):
  - a generated ID appears in the response header;
  - an incoming valid `X-Request-Id` is reused, and an oversized or invalid one is replaced;
  - MDC is empty after the request, including when the chain throws.
- **`MdcPropagatingExecutorTest`:** the task sees the caller's MDC, and the worker's MDC is cleared
  afterwards.
- **`ArchitectureTest`** should still pass: `logging` is a new package with no transport or
  persistence dependencies.

## Docs (same commit, per CLAUDE.md)

- `.claude/rules/logging.md`: JSON file and its fields, `requestId` MDC and header, async
  propagation, and that new MDC keys appear in Kibana automatically. Widen `paths` to include
  `src/main/resources/logback-spring.xml`, `**/logging/**` and `monitoring/logstash/**`.
- `.claude/rules/build-and-run.md`: the Docker log-file paragraph and the `--profile elk` command.
- `.claude/rules/architecture-overview.md`: add `RequestIdFilter` to the request flow ahead of
  `RateLimitFilter`. Also `rate-limiting.md`, for the order change.
- `docs/elk-efk-stack.md`: add a "What's implemented" section; the rest stays as background.
- `docs/design-document.md` (logging, Docker sections), `docs/recent-changes.md` (2026-12 entry),
  and `docs/project-overview.md` if it lists ports or services.
- Also mention the `X-Request-Id` header in the OpenAPI description (`OpenApiConfig`).

## Verification

1. `scripts/verify.sh --full`: Spotless, Error Prone with zero warnings, all tests including the
   new ones and ArchitectureTest, and `docker compose config -q`.
2. `docker compose up -d --build app`, then `curl -i localhost:8080/api/v1/events`:
   - the response has `X-Request-Id`;
   - `logs/app.json` has JSON lines with `requestId`;
   - the console and `logs/app.log` are unchanged text.
3. `docker compose --profile elk up -d`, wait for health, then:
   - `curl localhost:9200/_cat/indices/event-manager-logs-*` shows documents;
   - `curl 'localhost:9200/event-manager-logs-*/_search?q=requestId:<id>'` finds that request's
     lines, including a Cassandra async line after an admin event create;
   - Kibana at http://localhost:5601 has the data view.
4. `scripts/verify.sh --live`: the k6 smoke test still passes.
5. Commit and push (one commit, or two: app logging first, then the ELK compose stack).
