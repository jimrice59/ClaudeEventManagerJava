package com.eventmanager.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Stops callers from waiting on a Redis that is down. When Redis is unreachable, calls often hang
 * rather than being refused, so every call waits out the full Redis timeout (2s) before failing.
 * After one such failure the breaker <em>opens</em> for {@code redis.circuit-breaker.open-duration}:
 * {@link #execute} skips Redis and returns each caller's own fallback immediately. When that time is
 * up, exactly one call is let through as a probe — if it succeeds the breaker closes, if it fails the
 * breaker stays open for another period; every other call keeps getting its fallback meanwhile.
 *
 * <p>One instance is shared by everything that talks to the app's Redis, since they all depend on
 * the same server: the Spring cache ({@code CircuitBreakingCache}; fallback = miss / dropped write),
 * {@code RateLimiter} (fallback = allow, i.e. fail open) and {@code TicketHoldService} (fallback =
 * {@code ReservationsUnavailableException}, i.e. still fail closed, just without the wait).
 *
 * <p>Only connection failures and command timeouts trip it — the errors that mean "Redis is
 * unavailable". Other errors (e.g. a {@code SerializationException} for one cached value, or a Lua
 * script error) don't.
 */
@Slf4j
@Component
public class RedisCircuitBreaker {

    /** Sentinel for "closed"; open states hold the {@code System.nanoTime()} they stay open until. */
    private static final long CLOSED = Long.MIN_VALUE;

    private final long openNanos;
    private final LongSupplier nanoTime;
    private final AtomicLong openUntil = new AtomicLong(CLOSED);

    @Autowired
    public RedisCircuitBreaker(@Value("${redis.circuit-breaker.open-duration:5s}") Duration openDuration) {
        this(openDuration, System::nanoTime);
    }

    RedisCircuitBreaker(Duration openDuration, LongSupplier nanoTime) {
        this.openNanos = openDuration.toNanos();
        this.nanoTime = nanoTime;
    }

    /**
     * Runs {@code redisCall} unless the breaker is open, in which case returns {@code whenOpen.get()}
     * without touching Redis ({@code whenOpen} may also throw). Exceptions from {@code redisCall} are
     * recorded and rethrown unchanged, so callers keep their own error handling.
     */
    public <T> T execute(Supplier<T> redisCall, Supplier<T> whenOpen) {
        if (!allowRequest()) {
            return whenOpen.get();
        }
        try {
            T result = redisCall.get();
            recordSuccess();
            return result;
        } catch (RuntimeException e) {
            recordFailure(e);
            throw e;
        }
    }

    /** Whether a call may go to Redis now. While open, only the single probe caller gets true. */
    boolean allowRequest() {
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

    void recordSuccess() {
        if (openUntil.get() != CLOSED && openUntil.getAndSet(CLOSED) != CLOSED) {
            log.info("Redis reachable again; Redis circuit breaker closed");
        }
    }

    /** Records a failed call; opens the breaker if the error means Redis is unavailable. */
    void recordFailure(RuntimeException exception) {
        if (!isRedisUnavailable(exception)) {
            return;
        }
        if (openUntil.getAndSet(nanoTime.getAsLong() + openNanos) == CLOSED) {
            log.warn("Redis unavailable ({}); skipping Redis (cache, rate limiter, reservation holds) for {} ms "
                    + "at a time until it recovers", exception.toString(), Duration.ofNanos(openNanos).toMillis());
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
