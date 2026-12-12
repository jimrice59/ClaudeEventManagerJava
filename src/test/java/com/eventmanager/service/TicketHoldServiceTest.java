package com.eventmanager.service;

import com.eventmanager.config.RedisCircuitBreaker;
import com.eventmanager.exception.ReservationsUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Hold-value parsing and key naming. The Lua scripts themselves need a real Redis (the test
 * profile has none), so they're verified against the docker-compose Redis instead.
 */
class TicketHoldServiceTest {

    @Test
    void parsesUserIdAndExpiryFromTheHoldValue() {
        TicketHoldService.Hold hold = TicketHoldService.parse("42:1794500000000");

        assertThat(hold.userId()).isEqualTo(42L);
        assertThat(hold.expiresAt()).isEqualTo(Instant.ofEpochMilli(1794500000000L));
    }

    @Test
    void missingOrMalformedValuesMeanNoHold() {
        assertThat(TicketHoldService.parse(null)).isNull();
        assertThat(TicketHoldService.parse("")).isNull();
        assertThat(TicketHoldService.parse("no-colon")).isNull();
        assertThat(TicketHoldService.parse("abc:123")).isNull();
        assertThat(TicketHoldService.parse("42:notanumber")).isNull();
    }

    @Test
    void keysAreNamespacedPerTicketEventAndUser() {
        assertThat(TicketHoldService.holdKey(6L)).isEqualTo("hold:ticket:6");
        assertThat(TicketHoldService.eventIndexKey(4L)).isEqualTo("holds:event:4");
        assertThat(TicketHoldService.userIndexKey(42L)).isEqualTo("holds:user:42");
    }

    @Test
    @SuppressWarnings("unchecked")
    void failsClosedImmediatelyWithoutCallingRedisOnceTheCircuitBreakerIsOpen() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get("hold:ticket:6")).thenThrow(new RedisConnectionFailureException("Unable to connect to Redis"));
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(Duration.ofMinutes(1));
        TicketHoldService holds = new TicketHoldService(redis, new TicketReservationProperties(), breaker);

        assertThatThrownBy(() -> holds.getHold(6L)).isInstanceOf(ReservationsUnavailableException.class)
                .hasCauseInstanceOf(RedisConnectionFailureException.class);
        assertThat(breaker.isOpen()).isTrue();

        // Still fails closed (503), but without waiting on Redis.
        assertThatThrownBy(() -> holds.getHold(6L)).isInstanceOf(ReservationsUnavailableException.class);
        verify(values, times(1)).get("hold:ticket:6");
    }
}
