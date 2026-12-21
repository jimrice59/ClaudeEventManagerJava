package com.eventmanager.payment;

/**
 * The result of a refund attempt, kept separate from the generated MockPay models so nothing
 * outside {@link PaymentServiceClient} depends on them.
 *
 * @param status what happened
 * @param refundId MockPay's refund id ({@code ref_...}), a {@code SIMULATED-REFUND-...} id when
 *     payment-service calls are disabled, or {@code null} when no refund was created by this call
 */
public record RefundOutcome(Status status, String refundId) {

  /** What a refund attempt did. */
  public enum Status {
    /** MockPay refunded the payment (or replayed an earlier refund with the same key). */
    REFUNDED,
    /** Nothing was left to refund: the payment had already been fully refunded. */
    ALREADY_REFUNDED,
    /**
     * The refund didn't happen: timeout, connection failure, or an HTTP error such as 401, 404 or
     * 5xx. The payment is unchanged.
     */
    ERROR
  }
}
