package com.eventmanager.payment;

/**
 * The result of a payment attempt. MockPay's {@code COMPLETED} maps to {@link #APPROVED} and {@code
 * FAILED} to {@link #DECLINED}; see {@link PaymentServiceClient}.
 */
public enum PaymentOutcomeStatus {
  APPROVED,
  DECLINED,
  /**
   * The call itself failed — timeout, connection failure, or an unexpected HTTP status — not a
   * business decline.
   */
  ERROR
}
