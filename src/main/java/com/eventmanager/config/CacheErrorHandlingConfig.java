package com.eventmanager.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.cache.interceptor.CacheOperationInvocationContext;
import org.springframework.cache.interceptor.CacheResolver;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Makes the {@code @Cacheable}/{@code @CachePut}/{@code @CacheEvict} cache best-effort when Redis is
 * down, in two layers:
 * <ul>
 *   <li>{@link #errorHandler()} logs and swallows every cache get/put/evict/clear error. A failed get
 *       counts as a miss, so the annotated method runs and reads Postgres directly; a failed
 *       put/evict/clear is simply dropped.</li>
 *   <li>{@link #cacheResolver()} wraps every cache in a {@link CircuitBreakingCache}: after a
 *       connection failure or timeout, the cache is skipped entirely for
 *       {@code cache.circuit-breaker.open-duration} instead of each call waiting out the Redis
 *       timeout again (see {@link CacheCircuitBreaker}). One breaker is shared by all caches, since
 *       they all live in the same Redis.</li>
 * </ul>
 *
 * <p>Only Spring's cache abstraction is covered. Code that talks to Redis directly is unaffected —
 * in particular {@code TicketHoldService} still fails closed with
 * {@code ReservationsUnavailableException}, so e.g. {@code TicketService.getNumAvailableTickets}
 * (cached, but also reads the holds) still reports reservations as unavailable.
 *
 * <p>A dropped or skipped evict can leave a stale entry behind if Redis comes back with its data
 * intact; the entry's TTL (see {@link RedisConfig}) bounds that.
 */
@Slf4j
@Configuration
public class CacheErrorHandlingConfig implements CachingConfigurer {

    private final ObjectProvider<CacheManager> cacheManager;
    private final CacheCircuitBreaker circuitBreaker;

    // CacheManager is looked up lazily: CachingConfigurer beans are created early, before the
    // cache manager bean necessarily exists.
    public CacheErrorHandlingConfig(ObjectProvider<CacheManager> cacheManager,
                                    @Value("${cache.circuit-breaker.open-duration:5s}") Duration openDuration) {
        this.cacheManager = cacheManager;
        this.circuitBreaker = new CacheCircuitBreaker(openDuration);
    }

    @Override
    public CacheErrorHandler errorHandler() {
        return new LoggingCacheErrorHandler();
    }

    @Override
    public CacheResolver cacheResolver() {
        return new CircuitBreakingCacheResolver(cacheManager, circuitBreaker);
    }

    CacheCircuitBreaker circuitBreaker() {
        return circuitBreaker;
    }

    /** Resolves caches like Spring's {@code SimpleCacheResolver}, then wraps each in the breaker. */
    static class CircuitBreakingCacheResolver implements CacheResolver {

        private final ObjectProvider<CacheManager> cacheManager;
        private final CacheCircuitBreaker breaker;
        private final Map<String, CircuitBreakingCache> wrapped = new ConcurrentHashMap<>();

        CircuitBreakingCacheResolver(ObjectProvider<CacheManager> cacheManager, CacheCircuitBreaker breaker) {
            this.cacheManager = cacheManager;
            this.breaker = breaker;
        }

        @Override
        public Collection<? extends Cache> resolveCaches(CacheOperationInvocationContext<?> context) {
            Collection<String> names = context.getOperation().getCacheNames();
            List<Cache> caches = new ArrayList<>(names.size());
            for (String name : names) {
                Cache cache = cacheManager.getObject().getCache(name);
                if (cache == null) {
                    throw new IllegalArgumentException("Cannot find cache named '" + name + "' for "
                            + context.getOperation());
                }
                caches.add(wrapped.compute(name, (n, existing) ->
                        existing != null && existing.getDelegate() == cache
                                ? existing : new CircuitBreakingCache(cache, breaker)));
            }
            return caches;
        }
    }

    static class LoggingCacheErrorHandler implements CacheErrorHandler {

        @Override
        public void handleCacheGetError(RuntimeException exception, Cache cache, Object key) {
            log.warn("Cache '{}' get failed for key '{}', falling back to the database: {}",
                    cache.getName(), key, exception.toString());
        }

        @Override
        public void handleCachePutError(RuntimeException exception, Cache cache, Object key, Object value) {
            log.warn("Cache '{}' put failed for key '{}', result not cached: {}",
                    cache.getName(), key, exception.toString());
        }

        @Override
        public void handleCacheEvictError(RuntimeException exception, Cache cache, Object key) {
            log.warn("Cache '{}' evict failed for key '{}', entry may stay stale until its TTL: {}",
                    cache.getName(), key, exception.toString());
        }

        @Override
        public void handleCacheClearError(RuntimeException exception, Cache cache) {
            log.warn("Cache '{}' clear failed, entries may stay stale until their TTL: {}",
                    cache.getName(), exception.toString());
        }
    }
}
