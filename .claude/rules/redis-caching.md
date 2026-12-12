---
paths:
  - "src/main/java/com/eventmanager/service/**"
  - "src/main/java/com/eventmanager/config/RedisConfig.java"
  - "src/main/java/com/eventmanager/config/CacheErrorHandlingConfig.java"
  - "src/main/java/com/eventmanager/config/RedisCircuitBreaker.java"
  - "src/main/java/com/eventmanager/config/CircuitBreakingCache.java"
---

# Redis Caching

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

`getAllEvents` gets a much shorter TTL than the other four because it has no filter — any event create/update/delete invalidates it, so a long TTL would mean stale results after almost any write; the filtered `venuesByCity`/`performersByName`/`performersByGenre` queries are hit less often and change less often relative to reads, so a 30-minute TTL was judged an acceptable staleness/hit-rate trade-off. `"eventSearch"` stays at 30 seconds like `"allEvents"`, because any event write can change any event search. It replaced the old `"eventsByVenue"` (30 minutes) when `getEventsByVenue`/`getEventsBetween` were folded into `searchEvents`, so venue-filtered lists went from up to 30 minutes stale to up to 30 seconds. Date-bounded searches and `getAvailableTickets` remain uncached — an unbounded range of possible `start`/`end` or `page`/`size` argument combinations would fragment the cache into many near-unique, rarely-reused entries. `createAvailableTickets` (bulk-creates a whole event's worth of tickets) has no per-id cache entries to populate, so it isn't annotated. `backupAndDeleteAllForEvent` evicts nothing (there's no per-ticket cache) and relies on the 5-second TTL for `"availableTicketCounts"`. `TicketOperation` has no cache of its own — there's no `getById`-style read path for it, only writes (see cassandra-dual-write.md).

`PaymentCacheService`'s two caches (`payment:request:*`, 24h; `payment:idempotency-token:*`, 5min —
see payment-service-grpc.md) are **not** part of this `RedisCacheManager`/`@Cacheable` system at
all — like `RateLimiter`, they talk to Redis directly via `StringRedisTemplate` with ad-hoc keys
and explicit per-key TTLs, not named caches registered on the `RedisCacheManager` builder below.

Cache is configured in `RedisConfig` with JSON serialization (`GenericJackson2JsonRedisSerializer`) and a 1-hour TTL by default. Every cache with a non-default TTL (`"availableTicketCounts"` at 5 seconds; `"allEvents"` and `"eventSearch"` at 30 seconds; `"venuesByCity"`, `"performersByName"`, `"performersByGenre"` at 30 minutes) is built from that same default config via `.entryTtl(Duration)` and registered individually with `.withCacheConfiguration(name, config)` on the `RedisCacheManager` builder — `cacheDefaults(...)` only applies to caches with no such override (`"events"`, `"venues"`, `"performers"`, at 1 hour). `EventResponse`, `VenueDto`, `PerformerDto`, and `TicketResponse` all implement `Serializable` for this reason (the cached `Long` from `getNumAvailableTickets` and the cached `List<...>` results from the list endpoints need no such treatment — `List` and the DTOs it holds are already covered).

**`GenericJackson2JsonRedisSerializer`'s own no-arg `ObjectMapper` cannot serialize `java.time.LocalDateTime`** — it has no `JavaTimeModule` registered, unlike the app-wide `ObjectMapper` Spring Boot auto-configures for the REST API (which gets JSR-310 support automatically via `spring-boot-starter-json`). Every DTO with a `LocalDateTime` field (`EventResponse.eventDate`/`createdAt`/`updatedAt`, `TicketResponse.eventDate`) would throw `SerializationException` on first cache write, surfacing as a 500 on `getEventById`/`getAllEvents`/etc. — and since caching is disabled in the test profile (`spring.cache.type: none`), this class of bug is invisible to `mvn test` and only reproduces against a real Redis. `RedisConfig.redisObjectMapper()` fixes this by building its own `ObjectMapper` that replicates what the no-arg serializer does internally (all-field visibility via `setVisibility(PropertyAccessor.ALL, ANY)`, plus `activateDefaultTyping(..., NON_FINAL, PROPERTY)` so cached JSON carries `@class` metadata and deserializes back to the right concrete DTO) and additionally registers `JavaTimeModule`, then passes that mapper to `new GenericJackson2JsonRedisSerializer(objectMapper)`.

**Failure mode — fail open (cache only).** `CacheErrorHandlingConfig` (a `CachingConfigurer`) does two things:

- **Error handler.** Its `CacheErrorHandler` logs a WARN and swallows every cache get/put/evict/clear
  error (`RedisConnectionFailureException`, `QueryTimeoutException`, `SerializationException`, ...).
  A failed get counts as a miss, so the `@Cacheable` method runs and reads Postgres; a failed
  put/evict is dropped. Before this, every `@Cacheable` method threw with Redis down, and e.g.
  `GET /ui/events/{id}` returned `GlobalExceptionHandler` JSON instead of HTML.
- **Circuit breaker.** Its `cacheResolver()` wraps each cache from the `RedisCacheManager` bean (left
  unchanged) in a `CircuitBreakingCache`, all sharing the app-wide `RedisCircuitBreaker` bean (also used by the rate limiter and reservation holds — see below). A stopped Redis
  container makes calls *hang* until `spring.data.redis.timeout` (2s), not get refused, so without
  it every cache get and put waited 2s (measured live: 6s per `GET /api/v1/events/7`, 10s for
  `GET /ui/events/7`). After one connection failure or command timeout (not other errors, e.g. a
  `SerializationException`) the breaker opens for `redis.circuit-breaker.open-duration`
  (`REDIS_CIRCUIT_BREAKER_OPEN_DURATION`, default `5s`): gets are misses, puts/evicts are dropped,
  `get(key, loader)` calls the loader, and Redis isn't touched. When the period ends, exactly one
  call is let through as a probe (CAS) — success closes the breaker (INFO log), failure reopens it.
  Only the open/close transitions are logged by the breaker; the WARN per error comes from the
  error handler.

**One breaker for all Redis callers.** `RedisCircuitBreaker` (`com.eventmanager.config`, a
`@Component`) exposes `execute(redisCall, whenOpen)`; each caller supplies its own fallback, so each
keeps its own failure policy: the cache misses/drops (fail open), `RateLimiter` allows the request
(fail open), and `TicketHoldService` throws `ReservationsUnavailableException` (still **fail
closed**, 503 — just immediately). They share one breaker because they share one Redis: whichever
caller sees the first timeout opens it for all, and whichever call comes first after the open
period is the probe. `PaymentCacheService` is **not** behind it (it only runs during a purchase,
which needs a hold, so it's already short-circuited by the hold check). Measured live with Redis
stopped (`docker compose stop redis`): before, 6s per `GET /api/v1/events/7` and 10s per
`GET /ui/events/7`; with the cache-only breaker, 2s and 4s; with the shared breaker, ~10ms for
everything (reserve and the available count → 503 in ~10ms), except one probe request per 5s that
takes 2s. Once Redis returns, the next probe closes it ("Redis circuit breaker closed").

A dropped or skipped evict can leave a stale entry if Redis comes back with its data; the TTL bounds
it. Covered by `CacheErrorHandlingConfigTest` (the real `RedisConfig` against a dead Redis port),
`RedisCircuitBreakerTest`, and breaker tests in `RateLimiterTest` and `TicketHoldServiceTest`.
