package com.eventmanager.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.context.annotation.Configuration;

/**
 * Makes the {@code @Cacheable}/{@code @CachePut}/{@code @CacheEvict} cache best-effort: when Redis
 * is down (or a value can't be (de)serialized), the cache operation is logged and skipped instead
 * of failing the request. A failed get counts as a miss, so the annotated method runs and reads
 * Postgres directly; a failed put/evict/clear is simply dropped.
 *
 * <p>Only Spring's cache abstraction is covered. Code that talks to Redis directly is unaffected —
 * in particular {@code TicketHoldService} still fails closed with
 * {@code ReservationsUnavailableException}, so e.g. {@code TicketService.getNumAvailableTickets}
 * (cached, but also reads the holds) still reports reservations as unavailable.
 *
 * <p>A dropped evict can leave a stale entry behind if Redis comes back with its data intact; the
 * entry's TTL (see {@link RedisConfig}) bounds that.
 */
@Slf4j
@Configuration
public class CacheErrorHandlingConfig implements CachingConfigurer {

    @Override
    public CacheErrorHandler errorHandler() {
        return new LoggingCacheErrorHandler();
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
