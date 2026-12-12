package com.eventmanager.config;

import org.springframework.cache.Cache;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Wraps a cache so calls go through a {@link CacheCircuitBreaker}. While the breaker is open the
 * delegate is not called at all: reads are misses, writes and evictions are dropped. Errors from the
 * delegate are reported to the breaker and rethrown, so the {@code CacheErrorHandler} still logs
 * (and swallows) them.
 */
class CircuitBreakingCache implements Cache {

    private final Cache delegate;
    private final CacheCircuitBreaker breaker;

    CircuitBreakingCache(Cache delegate, CacheCircuitBreaker breaker) {
        this.delegate = delegate;
        this.breaker = breaker;
    }

    Cache getDelegate() {
        return delegate;
    }

    @Override
    public String getName() {
        return delegate.getName();
    }

    @Override
    public Object getNativeCache() {
        return delegate.getNativeCache();
    }

    @Override
    public ValueWrapper get(Object key) {
        return call(() -> delegate.get(key), null);
    }

    @Override
    public <T> T get(Object key, Class<T> type) {
        return call(() -> delegate.get(key, type), null);
    }

    @Override
    public <T> T get(Object key, Callable<T> valueLoader) {
        if (!breaker.allowRequest()) {
            try {
                return valueLoader.call();
            } catch (Exception e) {
                throw new ValueRetrievalException(key, valueLoader, e);
            }
        }
        return call(() -> delegate.get(key, valueLoader), null);
    }

    @Override
    public CompletableFuture<?> retrieve(Object key) {
        return delegate.retrieve(key);
    }

    @Override
    public <T> CompletableFuture<T> retrieve(Object key, Supplier<CompletableFuture<T>> valueLoader) {
        return delegate.retrieve(key, valueLoader);
    }

    @Override
    public void put(Object key, Object value) {
        call(() -> {
            delegate.put(key, value);
            return null;
        }, null);
    }

    @Override
    public ValueWrapper putIfAbsent(Object key, Object value) {
        return call(() -> delegate.putIfAbsent(key, value), null);
    }

    @Override
    public void evict(Object key) {
        call(() -> {
            delegate.evict(key);
            return null;
        }, null);
    }

    @Override
    public boolean evictIfPresent(Object key) {
        return call(() -> delegate.evictIfPresent(key), false);
    }

    @Override
    public void clear() {
        call(() -> {
            delegate.clear();
            return null;
        }, null);
    }

    @Override
    public boolean invalidate() {
        return call(delegate::invalidate, false);
    }

    private <T> T call(Supplier<T> action, T whenOpen) {
        if (!breaker.allowRequest()) {
            return whenOpen;
        }
        try {
            T result = action.get();
            breaker.recordSuccess();
            return result;
        } catch (RuntimeException e) {
            breaker.recordFailure(e);
            throw e;
        }
    }
}
