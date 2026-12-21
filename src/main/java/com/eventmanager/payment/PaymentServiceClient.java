package com.eventmanager.payment;

import com.eventmanager.payment.mockpay.api.PaymentsApi;
import com.eventmanager.payment.mockpay.model.PaymentCreate;
import com.eventmanager.payment.mockpay.model.PaymentOut;
import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Charges for tickets through the MockPay REST API, using the {@link PaymentsApi} client generated
 * from {@code api-specs/mockpay/openapi.json}. Every method maps MockPay's types to this
 * application's own {@link PaymentOutcome}; nothing outside this class (and {@link
 * com.eventmanager.config.MockPayClientConfig}) touches the generated code.
 *
 * <p>How a MockPay response maps to an outcome:
 *
 * <ul>
 *   <li>{@code 201} (or {@code 200}, an idempotent replay of the same request) with status {@code
 *       COMPLETED} → {@code APPROVED}, with MockPay's payment id as the confirmation id.
 *   <li>The same with status {@code FAILED} (e.g. {@code card_declined}, {@code
 *       insufficient_funds}) → {@code DECLINED}.
 *   <li>{@code 400} (e.g. {@code invalid_source_token}) → {@code DECLINED}: MockPay rejected the
 *       request before charging anything, so it is safe to release the ticket.
 *   <li>Anything else → {@code ERROR}, which leaves the ticket {@code PAYING}: {@code 409} (the
 *       idempotency key was already used with a different payload, so an earlier attempt may have
 *       charged), {@code 401} (bad API key), {@code 422}, {@code 5xx}, timeouts and connection
 *       failures.
 * </ul>
 *
 * <p>MockPay has no idempotency token of its own: the {@code paymentRequestId} is sent as its
 * {@code idempotency_key}, and the outcome's {@code idempotencyToken} carries MockPay's payment id,
 * the reference for looking the payment up later.
 *
 * <p>When {@code payment-service.enabled=false} (see {@link PaymentServiceProperties}), both
 * methods short-circuit before calling MockPay and return a simulated {@code APPROVED} outcome, so
 * {@code TicketService}'s purchase saga runs unchanged (RESERVED → PAYING → SOLD, PURCHASE
 * operation recorded) without a payment service to call.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentServiceClient {

  private final PaymentsApi paymentsApi;
  private final PaymentServiceProperties properties;

  /**
   * Prefix on every simulated confirmation id, so simulated sales are easy to find in
   * ticket_operations.
   */
  static final String SIMULATED_CONFIRMATION_PREFIX = "SIMULATED-";

  @PostConstruct
  void warnIfMisconfigured() {
    if (!properties.isEnabled()) {
      log.warn(
          "Payment service calls are DISABLED (payment-service.enabled=false): every ticket "
              + "purchase will be approved without charging anyone. Do not use this setting in production.");
    } else if (properties.getApiKey() == null || properties.getApiKey().isBlank()) {
      log.warn(
          "payment-service.api-key (PAYMENT_SERVICE_API_KEY) is not set: MockPay will reject "
              + "every purchase with 401 and tickets will be left PAYING.");
    }
  }

  /**
   * Charges {@code purchasePrice} (converted to integer cents) to {@code paymentToken} with {@code
   * POST /v1/payments}, using {@code paymentRequestId} as MockPay's idempotency key, so retrying
   * with the same id returns the original payment instead of charging twice. Waits up to {@code
   * payment-service.deadline} (120 seconds by default) for the response. Never throws for a decline
   * or for a call-level failure: both come back as a {@link PaymentOutcome}, so {@code
   * TicketService} can always run its second (completion) transaction.
   *
   * @param purchasePrice the ticket price in dollars, at most two decimal places (the {@code
   *     events.ticket_price} column has scale 2)
   */
  public PaymentOutcome purchaseTicket(
      String paymentRequestId,
      Long userId,
      String paymentToken,
      Long ticketId,
      BigDecimal purchasePrice) {
    if (!properties.isEnabled()) {
      log.info(
          "Payment service disabled — simulating APPROVED for paymentRequestId={}, ticketId={}, price={}",
          paymentRequestId,
          ticketId,
          purchasePrice);
      return simulatedApproval(paymentRequestId);
    }
    PaymentCreate request =
        new PaymentCreate()
            .amountCents(Math.toIntExact(toCents(purchasePrice)))
            .currency(properties.getCurrency())
            .sourceToken(paymentToken)
            .idempotencyKey(paymentRequestId);
    try {
      PaymentOut payment = paymentsApi.createPaymentV1PaymentsPost(request);
      log.info(
          "MockPay payment {} for paymentRequestId={}, ticketId={}, userId={}: status={}, failureReason={}",
          payment.getId(),
          paymentRequestId,
          ticketId,
          userId,
          payment.getStatus(),
          payment.getFailureReason());
      return toOutcome(payment);
    } catch (RestClientResponseException e) {
      if (e.getStatusCode().isSameCodeAs(HttpStatus.BAD_REQUEST)) {
        log.info(
            "MockPay rejected paymentRequestId={}, ticketId={} without charging: {}",
            paymentRequestId,
            ticketId,
            e.getResponseBodyAsString());
        return new PaymentOutcome(PaymentOutcomeStatus.DECLINED, null, null);
      }
      log.error(
          "MockPay call failed for paymentRequestId={}, ticketId={}: HTTP {} {}",
          paymentRequestId,
          ticketId,
          e.getStatusCode().value(),
          e.getResponseBodyAsString(),
          e);
      return new PaymentOutcome(PaymentOutcomeStatus.ERROR, null, null);
    } catch (RestClientException e) {
      log.error(
          "MockPay call failed for paymentRequestId={}, ticketId={}: {}",
          paymentRequestId,
          ticketId,
          e.getMessage(),
          e);
      return new PaymentOutcome(PaymentOutcomeStatus.ERROR, null, null);
    }
  }

  /**
   * Looks up an earlier payment by MockPay's payment id ({@code GET /v1/payments/{payment_id}}),
   * the id stored as a ticket operation's idempotency token. MockPay can't look a payment up by
   * idempotency key; to settle a ticket stuck in {@code PAYING} without a payment id, retry {@link
   * #purchaseTicket} with the same {@code paymentRequestId} and price, which MockPay answers with
   * the original payment. Not yet wired into an automatic sweep job; see
   * docs/payment-service-integration.md.
   */
  public PaymentOutcome getPaymentStatus(String paymentId) {
    if (!properties.isEnabled()) {
      return simulatedApproval(paymentId);
    }
    try {
      return toOutcome(paymentsApi.getPaymentV1PaymentsPaymentIdGet(paymentId));
    } catch (RestClientException e) {
      log.error("MockPay payment lookup failed for paymentId={}: {}", paymentId, e.getMessage(), e);
      return new PaymentOutcome(PaymentOutcomeStatus.ERROR, null, null);
    }
  }

  static long toCents(BigDecimal amount) {
    return amount.movePointRight(2).longValueExact();
  }

  /**
   * The idempotency token reuses the paymentRequestId, so a client retry with the same id gets the
   * same token back, as a real payment service does for a repeated request.
   */
  private PaymentOutcome simulatedApproval(String paymentRequestId) {
    return new PaymentOutcome(
        PaymentOutcomeStatus.APPROVED,
        SIMULATED_CONFIRMATION_PREFIX + UUID.randomUUID(),
        paymentRequestId);
  }

  private PaymentOutcome toOutcome(PaymentOut payment) {
    if (payment.getStatus() == null) {
      return new PaymentOutcome(PaymentOutcomeStatus.ERROR, null, null);
    }
    return switch (payment.getStatus()) {
      case COMPLETED ->
          new PaymentOutcome(PaymentOutcomeStatus.APPROVED, payment.getId(), payment.getId());
      case FAILED -> new PaymentOutcome(PaymentOutcomeStatus.DECLINED, null, payment.getId());
    };
  }
}
