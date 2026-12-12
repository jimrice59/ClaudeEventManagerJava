package com.eventmanager.config;

import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.serializer.SerializationException;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RedisCircuitBreakerTest {

    private final AtomicLong now = new AtomicLong(1_000);
    private final RedisCircuitBreaker breaker = new RedisCircuitBreaker(Duration.ofNanos(100), now::get);

    @Test
    void connectionFailureOpensItAndOnlyOneProbeGetsThroughOnceTheOpenPeriodEnds() {
        assertThat(breaker.allowRequest()).isTrue();

        breaker.recordFailure(new RedisConnectionFailureException("down"));
        assertThat(breaker.isOpen()).isTrue();
        assertThat(breaker.allowRequest()).isFalse();

        now.addAndGet(100);
        assertThat(breaker.allowRequest()).as("probe").isTrue();
        assertThat(breaker.allowRequest()).as("others while the probe runs").isFalse();

        breaker.recordSuccess();
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.allowRequest()).isTrue();
    }

    @Test
    void failedProbeKeepsItOpenForAnotherPeriod() {
        breaker.recordFailure(new QueryTimeoutException("timed out"));
        now.addAndGet(100);
        assertThat(breaker.allowRequest()).isTrue();

        breaker.recordFailure(new QueryTimeoutException("timed out"));
        now.addAndGet(99);
        assertThat(breaker.allowRequest()).isFalse();
        now.addAndGet(1);
        assertThat(breaker.allowRequest()).isTrue();
    }

    @Test
    void errorsThatDontMeanRedisIsDownDontOpenIt() {
        breaker.recordFailure(new SerializationException("bad value"));
        assertThat(breaker.isOpen()).isFalse();
    }

    @Test
    void openBreakerSkipsTheDelegateEntirely() {
        AtomicInteger delegateCalls = new AtomicInteger();
        AtomicBoolean redisDown = new AtomicBoolean(true);
        Cache redis = new ConcurrentMapCache("events") {
            @Override
            public ValueWrapper get(Object key) {
                delegateCalls.incrementAndGet();
                if (redisDown.get()) {
                    throw new RedisConnectionFailureException("down");
                }
                return super.get(key);
            }

            @Override
            public void put(Object key, Object value) {
                delegateCalls.incrementAndGet();
                super.put(key, value);
            }
        };
        Cache cache = new CircuitBreakingCache(redis, breaker);

        // First failure reaches Redis and is rethrown (so the CacheErrorHandler logs it).
        assertThatThrownBy(() -> cache.get(1L)).isInstanceOf(RedisConnectionFailureException.class);
        assertThat(delegateCalls).hasValue(1);

        // While open: miss, dropped write, value loader called directly — Redis untouched.
        assertThat(cache.get(1L)).isNull();
        cache.put(1L, "v");
        assertThat(cache.get(1L, () -> "loaded")).isEqualTo("loaded");
        assertThat(delegateCalls).hasValue(1);

        // Redis is back; the probe after the open period goes through and closes the breaker.
        redisDown.set(false);
        now.addAndGet(100);
        assertThat(cache.get(1L)).isNull();
        assertThat(delegateCalls).hasValue(2);
        assertThat(breaker.isOpen()).isFalse();
        cache.put(1L, "v");
        assertThat(cache.get(1L).get()).isEqualTo("v");
    }

    @Test
    void executeReturnsTheFallbackWithoutCallingRedisWhileOpen() {
        AtomicInteger redisCalls = new AtomicInteger();

        assertThatThrownBy(() -> breaker.execute(() -> {
            redisCalls.incrementAndGet();
            throw new RedisConnectionFailureException("down");
        }, () -> "fallback")).isInstanceOf(RedisConnectionFailureException.class);

        assertThat(breaker.execute(() -> {
            redisCalls.incrementAndGet();
            return "redis";
        }, () -> "fallback")).isEqualTo("fallback");
        assertThat(redisCalls).hasValue(1);
    }
}
