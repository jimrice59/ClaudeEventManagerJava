package com.eventmanager.config;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Wires the real {@link RedisConfig} cache manager against a Redis that isn't there (port 1,
 * nothing listens) and checks that {@code @Cacheable}/{@code @CachePut}/{@code @CacheEvict}
 * methods still run instead of throwing {@code RedisConnectionFailureException}.
 */
class CacheErrorHandlingConfigTest {

    @Test
    void cacheOperationsWithRedisDownFallThroughToTheMethod() {
        try (var ctx = newContext()) {
            CachedService service = ctx.getBean(CachedService.class);
            RedisCircuitBreaker breaker = ctx.getBean(RedisCircuitBreaker.class);
            assertThat(breaker.isOpen()).isFalse();

            // Failed get = miss: the method runs every time (nothing can be cached either).
            assertThat(service.get(1L)).isEqualTo("value-1");
            assertThat(service.get(1L)).isEqualTo("value-1");
            assertThat(service.calls()).isEqualTo(2);
            // The first connection failure opened the shared breaker: later calls skip Redis.
            assertThat(breaker.isOpen()).isTrue();

            assertThat(service.put(2L)).isEqualTo("value-2");
            assertThatCode(() -> service.evict(1L)).doesNotThrowAnyException();
            assertThatCode(() -> service.clear()).doesNotThrowAnyException();
        }
    }

    /** Boot's conversion service, so the {@code @Value} "5s" default binds to a Duration as in the app. */
    private static AnnotationConfigApplicationContext newContext() {
        var ctx = new AnnotationConfigApplicationContext();
        ctx.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance());
        ctx.register(TestConfig.class);
        ctx.refresh();
        return ctx;
    }

    @Test
    void handlerSwallowsEveryKindOfCacheError() {
        var handler = new CacheErrorHandlingConfig.LoggingCacheErrorHandler();
        var cache = new org.springframework.cache.concurrent.ConcurrentMapCache("events");
        var failure = new IllegalStateException("redis down");

        assertThatCode(() -> {
            handler.handleCacheGetError(failure, cache, 1L);
            handler.handleCachePutError(failure, cache, 1L, "v");
            handler.handleCacheEvictError(failure, cache, 1L);
            handler.handleCacheClearError(failure, cache);
        }).doesNotThrowAnyException();
    }

    @Configuration
    @EnableCaching
    @Import({RedisConfig.class, CacheErrorHandlingConfig.class, RedisCircuitBreaker.class})
    static class TestConfig {

        @Bean
        LettuceConnectionFactory redisConnectionFactory() {
            LettuceClientConfiguration client = LettuceClientConfiguration.builder()
                    .commandTimeout(Duration.ofMillis(500))
                    .clientOptions(ClientOptions.builder()
                            .autoReconnect(false)
                            .socketOptions(SocketOptions.builder().connectTimeout(Duration.ofMillis(500)).build())
                            .build())
                    .build();
            return new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", 1), client);
        }

        @Bean
        CachedService cachedService() {
            return new CachedService();
        }
    }

    static class CachedService {
        final AtomicInteger calls = new AtomicInteger();

        public int calls() {
            return calls.get();
        }

        @Cacheable(value = "events", key = "#id")
        public String get(Long id) {
            calls.incrementAndGet();
            return "value-" + id;
        }

        @CachePut(value = "events", key = "#id")
        public String put(Long id) {
            return "value-" + id;
        }

        @CacheEvict(value = "events", key = "#id")
        public void evict(Long id) {
        }

        @CacheEvict(value = "events", allEntries = true)
        public void clear() {
        }
    }
}
