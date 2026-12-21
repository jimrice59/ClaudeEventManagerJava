# Build & Run Commands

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
# code — e.g. a stale image still mapping the removed `events.tickets_available` column fails every
# events query with `column e1_0.tickets_available does not exist`. Only the app container is
# recreated; infrastructure containers and their data are untouched.
docker compose up -d --build app

# A long-lived Postgres volume can also go stale in a way rebuilding can't fix: there is no
# migration tool, and `ddl-auto: update` adds new columns but never rewrites an existing CHECK
# constraint. Hibernate generates one per @Enumerated(STRING) column when the table is first
# created, so adding an enum value later (e.g. TicketStatus.PAYING, TicketOperationType
# PAYMENT_DECLINED/PAYMENT_ERROR) fails with `violates check constraint "tickets_status_check"`
# (or `ticket_operations_operation_check`). Compare the constraints with the Java enums:
#   docker exec eventmanager-postgres psql -U postgres -d eventdb -c \
#     "SELECT conrelid::regclass, pg_get_constraintdef(oid) FROM pg_constraint WHERE contype='c';"
# and widen the stale one, e.g.:
#   ALTER TABLE tickets DROP CONSTRAINT tickets_status_check;
#   ALTER TABLE tickets ADD CONSTRAINT tickets_status_check
#     CHECK (status IN ('AVAILABLE','RESERVED','PAYING','SOLD'));
# (Or `docker compose down -v` to drop all volumes and let Hibernate recreate everything — this
# deletes all data, including registered users.)

# Cassandra has the same blind spot: `schema-action: create_if_not_exists` never alters a table, so
# a field added to a Cassandra entity breaks every insert into it. At startup, CassandraSchemaCheck
# logs "Cassandra schema drift: ... run: ALTER TABLE ..." with the exact statement; run it via
#   docker exec -it eventmanager-cassandra cqlsh -e "ALTER TABLE event_manager.<table> ADD (...);"
# (CASSANDRA_SCHEMA_CHECK_FAIL_ON_MISMATCH=true makes the app refuse to start instead.)

# App + Traefik — adds Traefik reverse proxy (port 80) and dashboard (port 9000)
docker compose --profile traefik up -d

# Compile — also runs protobuf-maven-plugin (this app's own gRPC API, see grpc-api-server.md)
# and openapi-generator-maven-plugin (the MockPay payment client, generated from
# api-specs/mockpay/openapi.json; see payment-service.md). The first build on a machine needs
# network access: os-maven-plugin + protobuf-maven-plugin download a native
# protoc/protoc-gen-grpc-java binary from Maven Central for the host's OS/arch classifier.
# Error Prone also runs here (compile-time bug checks: ERROR fails the build, WARNING is printed;
# `-q` hides the warnings). It relies on the jdk.compiler flags in .mvn/jvm.config.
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
JAVA_HOME=... $MVN test -Dtest=<ClassName>

# Package jar
JAVA_HOME=... $MVN package -DskipTests

# Run packaged jar
java -jar target/event-manager-1.0.0.jar
```

## Docker

**Log file.** In docker compose, the app container also writes its log to `./logs/app.log` on the
host (bind-mounted at `/var/log/event-manager`), via Spring Boot's `LOGGING_FILE_NAME`. Console
output, and so `docker logs`, is unchanged. Logback rolls the file at `APP_LOG_MAX_FILE_SIZE`
(default `10MB`) and keeps `APP_LOG_MAX_HISTORY` (default `7`) days. `APP_LOG_FILE= docker compose up
-d app` (empty) turns the file off. Changing any of these recreates only the app container
(`docker compose up -d app`); no rebuild is needed. `logs/` is git- and docker-ignored.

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

Dockerfile gotchas: the build stage must `COPY .mvn` before running Maven, because `.mvn/jvm.config` carries the `jdk.compiler` flags Error Prone needs (without it every image build fails with `IllegalAccessError ... does not export com.sun.tools.javac.api`). And the build stage's `dependency:go-offline` layer only pre-fetches declared `<dependencies>`, not plugin-execution artifacts. `protobuf-maven-plugin`'s `protocArtifact`/`pluginArtifact` (the native protoc/protoc-gen-grpc-java binaries, see grpc-api-server.md) are still fetched during the actual build step, so the image build needs network access even with a warm dependency cache.

All config values default to localhost with `postgres/postgres` credentials; every setting is overridable via the `${ENV_VAR:default}` placeholders in `application.yml`. There is no payment service in docker-compose itself. The MockPay client opens no connection until a purchase is attempted, so the app starts fine without one. With the call enabled and MockPay not running, every purchase would fail with 502 and leave the ticket stuck `PAYING`, so `docker-compose.yml` sets `PAYMENT_SERVICE_ENABLED` to `false` by default (`${PAYMENT_SERVICE_ENABLED:-false}`): every purchase is approved with a simulated `SIMULATED-...` confirmation id and nothing calls out (dev/demo only). `application.yml` itself defaults to `true`, so `mvn spring-boot:run` and the packaged jar do call the payment service unless you export `PAYMENT_SERVICE_ENABLED=false`. Run `PAYMENT_SERVICE_ENABLED=true docker compose up -d app` to charge through MockPay running on the host (compose points the app at `http://host.docker.internal:8000` with MockPay's test key `sk_test_demo`; override with `PAYMENT_SERVICE_URL`/`PAYMENT_SERVICE_API_KEY`); for `mvn spring-boot:run`, export `PAYMENT_SERVICE_API_KEY=sk_test_demo`. See payment-service.md. The Dockerfile copies `api-specs/` into the build stage, because the payment client is generated from `api-specs/mockpay/openapi.json`. This application's own gRPC server (port `9091` by default, exposed in `docker-compose.yml` alongside `8080`) starts with the app itself — see grpc-api-server.md and docs/grpc-api-exposure.md.

Both the REST API/web UI (HTTPS, via `server.ssl.*`, Spring Boot's own Tomcat config) and this
application's own gRPC server (`grpc-api.tls.*`) are plaintext by default; `certs/generate-dev-certs.sh`
generates a matching self-signed cert for local TLS testing of both — see certs/README.md and
grpc-api-server.md.

`docker compose up -d` also starts Prometheus (port 9090) and Grafana (port 3000, `admin`/`admin`); see monitoring.md. The optional Traefik reverse proxy (`--profile traefik`) is covered in traefik.md.

## Connecting to PostgreSQL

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

Test accounts (user/admin), getting a JWT, and running with auth disabled (`dev` profile): see the
`dev-test-users` skill (`.claude/skills/dev-test-users/SKILL.md`).
