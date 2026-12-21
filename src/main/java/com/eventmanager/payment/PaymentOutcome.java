package com.eventmanager.payment;

/**
 * This application's own representation of a payment attempt's result, kept separate from the
 * MockPay model classes generated from {@code api-specs/mockpay/openapi.json}, so nothing outside
 * {@link PaymentServiceClient} depends on them.
 *
 * @param status outcome, or {@link PaymentOutcomeStatus#ERROR} if the call itself failed (timeout,
 *     connection failure, unexpected HTTP status) rather than returning a business decision
 * @param confirmationId set only when {@code status == APPROVED}
 * @param idempotencyToken MockPay's payment id, set whenever MockPay created a payment ({@code
 *     APPROVED}, or {@code DECLINED} with status {@code FAILED}); {@code null} when the request was
 *     rejected before a payment existed, or the call failed outright
 */
public record PaymentOutcome(
    PaymentOutcomeStatus status, String confirmationId, String idempotencyToken) {}
