package com.eventmanager.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Stops cache calls from waiting on a Redis that is down. When Redis is unreachable, connection
 * attempts often hang rather than being refused, so every cache call waits out the full Redis
 * timeout (2s) before failing. After one such failure the breaker <em>opens</em> for
 * {@code openDuration}: cache calls are skipped (gets are misses, puts/evicts are dropped) without
 * touching Redis. When that time is up, exactly one caller is let through as a probe — if it
 * succeeds the breaker closes, if it fails the breaker stays open for another {@code openDuration};
 * everyone else keeps skipping the cache in the meantime.
 *
 * <p>Only connection failures and command timeouts trip it — the errors that mean "Redis is
 * unavailable". Other cache errors (e.g. a {@code SerializationException} for one value) don't.
 */
@Slf4j
public class CacheCircuitBreaker {

    /** Sentinel for "closed"; open states hold the {@code System.nanoTime()} they stay open until. */
    private static final long CLOSED = Long.MIN_VALUE;

    private final long openNanos;
    private final LongSupplier nanoTime;
    private final AtomicLong openUntil = new AtomicLong(CLOSED);

    public CacheCircuitBreaker(Duration openDuration) {
        this(openDuration, System::nanoTime);
    }

    CacheCircuitBreaker(Duration openDuration, LongSupplier nanoTime) {
        this.openNanos = openDuration.toNanos();
        this.nanoTime = nanoTime;
    }

    /** Whether a cache call may go to Redis now. While open, only the single probe caller gets true. */
    public boolean allowRequest() {
        long until = openUntil.get();
        if (until == CLOSED) {
            return true;
        }
        long now = nanoTime.getAsLong();
        if (now - until < 0) {
            return false;
        }
        // Open period is over: the caller that wins this CAS is the probe; the rest keep skipping
        // until the probe's outcome either closes the breaker or pushes openUntil out again.
        return openUntil.compareAndSet(until, now + openNanos);
    }

    public void recordSuccess() {
        if (openUntil.get() != CLOSED && openUntil.getAndSet(CLOSED) != CLOSED) {
            log.info("Redis cache reachable again; cache circuit breaker closed");
        }
    }

    /** Records a failed cache call; opens the breaker if the error means Redis is unavailable. */
    public void recordFailure(RuntimeException exception) {
        if (!isRedisUnavailable(exception)) {
            return;
        }
        if (openUntil.getAndSet(nanoTime.getAsLong() + openNanos) == CLOSED) {
            log.warn("Redis cache unavailable ({}); skipping the cache for {} ms at a time until it recovers",
                    exception.toString(), Duration.ofNanos(openNanos).toMillis());
        }
    }

    public boolean isOpen() {
        return openUntil.get() != CLOSED;
    }

    static boolean isRedisUnavailable(RuntimeException exception) {
        return exception instanceof RedisConnectionFailureException
                || exception instanceof QueryTimeoutException;
    }
}
