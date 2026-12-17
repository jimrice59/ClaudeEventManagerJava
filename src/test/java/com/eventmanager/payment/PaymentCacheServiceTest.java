package com.eventmanager.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

@ExtendWith(MockitoExtension.class)
class PaymentCacheServiceTest {

  @Mock private StringRedisTemplate redisTemplate;
  @Mock private ValueOperations<String, String> valueOps;
  @InjectMocks private PaymentCacheService service;

  @Test
  void cachePaymentRequest_storesTheTicketIdFor24Hours() {
    when(redisTemplate.opsForValue()).thenReturn(valueOps);

    service.cachePaymentRequest("req-1", 42L);

    verify(valueOps).set("payment:request:req-1", "42", Duration.ofHours(24));
  }

  @Test
  void findTicketIdForPaymentRequest_present_parsesTheId() {
    when(redisTemplate.opsForValue()).thenReturn(valueOps);
    when(valueOps.get("payment:request:req-1")).thenReturn("42");

    assertThat(service.findTicketIdForPaymentRequest("req-1")).contains(42L);
  }

  @Test
  void findTicketIdForPaymentRequest_missing_isEmpty() {
    when(redisTemplate.opsForValue()).thenReturn(valueOps);

    assertThat(service.findTicketIdForPaymentRequest("req-1")).isEmpty();
  }

  @Test
  void cacheIdempotencyToken_storesItFor5Minutes() {
    when(redisTemplate.opsForValue()).thenReturn(valueOps);

    service.cacheIdempotencyToken("req-1", "tok");

    verify(valueOps).set("payment:idempotency-token:req-1", "tok", Duration.ofMinutes(5));
  }

  @Test
  void cacheIdempotencyToken_nullOrBlank_writesNothing() {
    service.cacheIdempotencyToken("req-1", null);
    service.cacheIdempotencyToken("req-1", "  ");

    verifyNoInteractions(redisTemplate);
  }

  @Test
  void findIdempotencyToken_presentAndMissing() {
    when(redisTemplate.opsForValue()).thenReturn(valueOps);
    when(valueOps.get("payment:idempotency-token:req-1")).thenReturn("tok");

    assertThat(service.findIdempotencyToken("req-1")).contains("tok");
    assertThat(service.findIdempotencyToken("req-2")).isEmpty();
  }
}
