---
paths:
  - "src/main/java/com/eventmanager/service/**"
  - "src/main/java/com/eventmanager/repository/**"
  - "src/main/java/com/eventmanager/config/AsyncConfig.java"
---

# I/O Model & Transaction Conventions

## I/O model

**Postgres** calls are synchronous and blocking. Spring Data JPA uses JDBC — every `findById`, `save`, and `deleteById` holds the request thread until Postgres responds. The app is servlet-based (`spring-boot-starter-web`, Tomcat), so each request occupies one thread for its full duration. Concurrency is handled via **virtual threads** (see below) rather than a reactive stack.

**Virtual threads** (`spring.threads.virtual.enabled: true` in `application.yml`) configure Tomcat to dispatch every inbound request on a Java 21 virtual thread instead of a platform thread. When a virtual thread blocks on JDBC, the underlying carrier thread is unmounted by the JVM and picks up other work — effectively giving unlimited concurrent requests without the memory and scheduling cost of thousands of platform threads. No code changes are required: all existing synchronous JDBC/JPA calls benefit automatically. This is the correct approach for a servlet-based app with blocking I/O; making service methods `@Async` with `CompletableFuture` would add a thread-hop without benefit since the request still has to wait for the result. True non-blocking Postgres would require a reactive stack (R2DBC + WebFlux), which is a significant architectural rewrite.

**Cassandra** writes are asynchronous via Spring's `@Async` mechanism. After the Postgres write commits, both `PerformerService` and `EventService` call the appropriate `CassandraAsyncWriter` method (`savePerformer`/`deletePerformer`, or `saveEvent` — `EventService.deleteEvent` deliberately leaves the event's Cassandra copy in place, see cassandra-dual-write.md), which returns immediately — the actual Cassandra I/O runs on the `cassandraExecutor` virtual-thread executor (configured in `AsyncConfig`). The HTTP response is returned before the Cassandra write completes.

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

## Transaction conventions

All service methods are explicitly annotated — no implicit transaction boundary is relied upon:
- Read-only methods use `@Transactional(readOnly = true)` — allows connection reuse and DB-side read optimization
- Write methods use `@Transactional` — rolls back on any unchecked exception
- `AuthService.login` is `@Transactional(readOnly = true)`: it makes two DB reads (one via `authenticationManager.authenticate` → `UserDetailsServiceImpl`, one direct `userRepository.findByUsername`) and wrapping them ensures a single connection

Cassandra writes in `PerformerService` and `EventService` happen after the JPA call and are outside the Postgres transaction boundary. A Cassandra failure after Postgres commits is not rolled back — accepted limitation of dual-store without a distributed transaction coordinator.

**Three deliberate exceptions to "every service method is `@Transactional`-annotated"**, all in
`TicketService`. The smaller one is `reserveAvailableTicket`: it may back off and retry (see
ticket-status-state-machine.md), so it runs each attempt as its own short `TransactionTemplate`
transaction rather than holding one connection open across the backoff sleeps. The main one is
`TicketService.purchaseTicket`, a saga spanning a slow external call (a REST call to the MockPay
payment service, with a 120-second read timeout) and is *not* `@Transactional` itself — wrapping the whole
thing in one transaction would pin a HikariCP connection and a row lock on the ticket for the
call's full duration. Instead it builds a `TransactionTemplate` from an injected
`PlatformTransactionManager` and runs two short transactions programmatically
(`beginPayment`/`completePayment`), with no transaction open at all while the payment call is in
flight. Those two methods are plain, unannotated private methods invoked via self-invocation from
inside the `TransactionTemplate` lambda — `@Transactional` would silently do nothing there anyway,
since self-invocation bypasses the Spring AOP proxy the annotation relies on, the same reason
`@Async` requires a different bean (see above). See payment-service.md and
docs/payment-service-integration.md, "Why two transactions instead of one". `cancelTicket` follows the same shape for its MockPay refund: `beginCancel` validates, the refund runs with no transaction open, and `completeCancel` writes.

**Row locks in ticket transitions:** the Postgres transitions (the purchase saga and cancel; reserving and releasing are Redis holds, see reservation-holds.md) load the ticket with
`SELECT ... FOR UPDATE` (`TicketRepository.findByIdForUpdate`), so the lock lives exactly as long as
that method's transaction (or, in the purchase saga, each of its two `TransactionTemplate` steps).
Locking is pessimistic because `Ticket` has no `@Version` column, and adding one to an existing
table without a migration tool would leave it NULL on every row.
