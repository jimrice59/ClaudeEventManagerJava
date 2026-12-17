package com.eventmanager.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.data.redis.RedisConnectionFailureException;

/**
 * The closed (healthy) path, plus how a delegate failure trips the breaker. What an open breaker
 * does is covered in {@link RedisCircuitBreakerTest}.
 */
class CircuitBreakingCacheTest {

  private ConcurrentMapCache delegate;
  private RedisCircuitBreaker breaker;
  private CircuitBreakingCache cache;

  @BeforeEach
  void setUp() {
    delegate = new ConcurrentMapCache("events");
    breaker = new RedisCircuitBreaker(Duration.ofMinutes(1));
    cache = new CircuitBreakingCache(delegate, breaker);
  }

  @Test
  void nameAndNativeCache_comeFromTheDelegate() {
    assertThat(cache.getName()).isEqualTo("events");
    assertThat(cache.getNativeCache()).isSameAs(delegate.getNativeCache());
    assertThat(cache.getDelegate()).isSameAs(delegate);
  }

  @Test
  void putAndGet_closed_goThroughToTheDelegate() {
    cache.put("k", "v");

    assertThat(delegate.get("k", String.class)).isEqualTo("v");
    assertThat(cache.get("k").get()).isEqualTo("v");
    assertThat(cache.get("k", String.class)).isEqualTo("v");
    assertThat(cache.get("missing")).isNull();
  }

  @Test
  void getWithLoader_closed_loadsOnceThenServesTheCachedValue() {
    assertThat(cache.get("k", () -> "loaded")).isEqualTo("loaded");
    assertThat(cache.get("k", () -> "not used")).isEqualTo("loaded");
  }

  @Test
  void putIfAbsent_closed_keepsTheExistingValue() {
    cache.put("k", "first");

    assertThat(cache.putIfAbsent("k", "second").get()).isEqualTo("first");
    assertThat(delegate.get("k", String.class)).isEqualTo("first");
  }

  @Test
  void evictAndClear_closed_removeFromTheDelegate() {
    cache.put("a", 1);
    cache.put("b", 2);

    cache.evict("a");
    assertThat(delegate.get("a")).isNull();
    assertThat(cache.evictIfPresent("b")).isTrue();
    assertThat(cache.evictIfPresent("b")).isFalse();

    cache.put("c", 3);
    cache.clear();
    assertThat(delegate.get("c")).isNull();
  }

  @Test
  void get_delegateConnectionFailure_isRethrownAndOpensTheBreaker() {
    Cache failing = mock(Cache.class);
    when(failing.get("k")).thenThrow(new RedisConnectionFailureException("down"));
    CircuitBreakingCache wrapped = new CircuitBreakingCache(failing, breaker);

    assertThatThrownBy(() -> wrapped.get("k")).isInstanceOf(RedisConnectionFailureException.class);
    assertThat(breaker.isOpen()).isTrue();
  }
}
