package com.eventmanager.payment;

import java.time.Duration;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Bound from {@code payment-service.*} in application.yml, for the MockPay REST payment service
 * (spec: {@code api-specs/mockpay/openapi.json}).
 *
 * <ul>
 *   <li>{@code baseUrl} ({@code PAYMENT_SERVICE_URL}): MockPay's root URL; the client appends
 *       {@code /v1/payments}.
 *   <li>{@code apiKey} ({@code PAYMENT_SERVICE_API_KEY}): the merchant API key, sent as {@code
 *       Authorization: Bearer <key>}. No default, so it never ends up in the repo; MockPay's local
 *       test key is {@code sk_test_demo}.
 *   <li>{@code currency} ({@code PAYMENT_SERVICE_CURRENCY}): ISO 4217 code sent with every payment.
 *   <li>{@code deadline} ({@code PAYMENT_SERVICE_DEADLINE}): how long to wait for MockPay's
 *       response (the read timeout), 120 seconds by default. {@code connectTimeout} ({@code
 *       PAYMENT_SERVICE_CONNECT_TIMEOUT}) is separate, so an unreachable service fails in seconds.
 * </ul>
 *
 * <p>{@code enabled} ({@code PAYMENT_SERVICE_ENABLED}, default {@code true}) is a toggle for the
 * outbound call itself: when {@code false}, {@link PaymentServiceClient} never contacts the payment
 * service and approves every purchase with a simulated confirmation, for local development and
 * demos. Never disable it in a real deployment: every purchase would succeed without charging
 * anyone.
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "payment-service")
public class PaymentServiceProperties {

  private boolean enabled = true;
  private String baseUrl = "http://localhost:8000";
  private String apiKey = "";
  private String currency = "USD";
  private Duration deadline = Duration.ofMinutes(2);
  private Duration connectTimeout = Duration.ofSeconds(5);
}
