package com.eventmanager.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.eventmanager.payment.mockpay.api.PaymentsApi;
import com.eventmanager.payment.mockpay.api.RefundsApi;
import com.eventmanager.payment.mockpay.model.PaymentCreate;
import com.eventmanager.payment.mockpay.model.PaymentOut;
import com.eventmanager.payment.mockpay.model.RefundCreate;
import com.eventmanager.payment.mockpay.model.RefundOut;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;

/**
 * Covers the payment-service.enabled toggle and how MockPay responses map to {@link
 * PaymentOutcome}s. The generated {@link PaymentsApi} is mocked; the live HTTP path was checked
 * against a running MockPay.
 */
@ExtendWith(MockitoExtension.class)
class PaymentServiceClientTest {

  @Mock private PaymentsApi paymentsApi;
  @Mock private RefundsApi refundsApi;

  private PaymentServiceProperties properties;
  private PaymentServiceClient client;

  @BeforeEach
  void setUp() {
    properties = new PaymentServiceProperties();
    client = new PaymentServiceClient(paymentsApi, refundsApi, properties);
  }

  @Test
  void purchaseTicket_whenDisabled_approvesWithoutCallingPaymentService() {
    properties.setEnabled(false);

    PaymentOutcome outcome = client.purchaseTicket("req-1", 7L, "tok", 4L, new BigDecimal("50.00"));

    assertThat(outcome.status()).isEqualTo(PaymentOutcomeStatus.APPROVED);
    assertThat(outcome.confirmationId())
        .startsWith(PaymentServiceClient.SIMULATED_CONFIRMATION_PREFIX);
    assertThat(outcome.idempotencyToken()).isEqualTo("req-1");
    verifyNoInteractions(paymentsApi);
  }

  @Test
  void getPaymentStatus_whenDisabled_approvesWithoutCallingPaymentService() {
    properties.setEnabled(false);

    PaymentOutcome outcome = client.getPaymentStatus("pay_1");

    assertThat(outcome.status()).isEqualTo(PaymentOutcomeStatus.APPROVED);
    verifyNoInteractions(paymentsApi);
  }

  @Test
  void purchaseTicket_completed_sendsCentsAndIdempotencyKeyAndApproves() {
    assertThat(properties.isEnabled()).as("enabled by default").isTrue();
    when(paymentsApi.createPaymentV1PaymentsPost(any()))
        .thenReturn(payment("pay_1", PaymentOut.StatusEnum.COMPLETED));

    PaymentOutcome outcome =
        client.purchaseTicket("req-1", 7L, "tok_visa", 4L, new BigDecimal("12.50"));

    ArgumentCaptor<PaymentCreate> request = ArgumentCaptor.forClass(PaymentCreate.class);
    verify(paymentsApi).createPaymentV1PaymentsPost(request.capture());
    assertThat(request.getValue().getAmountCents()).isEqualTo(1250);
    assertThat(request.getValue().getCurrency()).isEqualTo("USD");
    assertThat(request.getValue().getSourceToken()).isEqualTo("tok_visa");
    assertThat(request.getValue().getIdempotencyKey()).isEqualTo("req-1");
    assertThat(outcome)
        .isEqualTo(new PaymentOutcome(PaymentOutcomeStatus.APPROVED, "pay_1", "pay_1"));
  }

  @Test
  void purchaseTicket_failed_declinesWithPaymentId() {
    when(paymentsApi.createPaymentV1PaymentsPost(any()))
        .thenReturn(payment("pay_2", PaymentOut.StatusEnum.FAILED).failureReason("card_declined"));

    PaymentOutcome outcome =
        client.purchaseTicket("req-1", 7L, "tok_decline", 4L, new BigDecimal("50.00"));

    assertThat(outcome).isEqualTo(new PaymentOutcome(PaymentOutcomeStatus.DECLINED, null, "pay_2"));
  }

  @Test
  void purchaseTicket_badRequest_declinesBecauseNothingWasCharged() {
    when(paymentsApi.createPaymentV1PaymentsPost(any()))
        .thenThrow(httpError(HttpStatus.BAD_REQUEST, "invalid_source_token"));

    PaymentOutcome outcome =
        client.purchaseTicket("req-1", 7L, "tok_bogus", 4L, new BigDecimal("50.00"));

    assertThat(outcome).isEqualTo(new PaymentOutcome(PaymentOutcomeStatus.DECLINED, null, null));
  }

  @Test
  void purchaseTicket_idempotencyConflict_isAnError() {
    when(paymentsApi.createPaymentV1PaymentsPost(any()))
        .thenThrow(httpError(HttpStatus.CONFLICT, "idempotency_conflict"));

    PaymentOutcome outcome = client.purchaseTicket("req-1", 7L, "tok", 4L, new BigDecimal("50.00"));

    assertThat(outcome.status()).isEqualTo(PaymentOutcomeStatus.ERROR);
  }

  @Test
  void purchaseTicket_timeoutOrConnectionFailure_isAnError() {
    when(paymentsApi.createPaymentV1PaymentsPost(any()))
        .thenThrow(new ResourceAccessException("Read timed out"));

    PaymentOutcome outcome = client.purchaseTicket("req-1", 7L, "tok", 4L, new BigDecimal("50.00"));

    assertThat(outcome).isEqualTo(new PaymentOutcome(PaymentOutcomeStatus.ERROR, null, null));
  }

  @Test
  void getPaymentStatus_whenEnabled_looksUpByPaymentId() {
    when(paymentsApi.getPaymentV1PaymentsPaymentIdGet("pay_1"))
        .thenReturn(payment("pay_1", PaymentOut.StatusEnum.COMPLETED));

    PaymentOutcome outcome = client.getPaymentStatus("pay_1");

    assertThat(outcome.status()).isEqualTo(PaymentOutcomeStatus.APPROVED);
  }

  @Test
  void refundPayment_whenDisabled_simulatesWithoutCallingPaymentService() {
    properties.setEnabled(false);

    RefundOutcome outcome = client.refundPayment("pay_1", 4L);

    assertThat(outcome.status()).isEqualTo(RefundOutcome.Status.REFUNDED);
    assertThat(outcome.refundId()).startsWith(PaymentServiceClient.SIMULATED_REFUND_PREFIX);
    verifyNoInteractions(refundsApi);
  }

  @Test
  void refundPayment_refundsInFullKeyedByPaymentId() {
    when(refundsApi.createRefundV1PaymentsPaymentIdRefundsPost(eq("pay_1"), any()))
        .thenReturn(new RefundOut().id("ref_1").amountCents(1500));

    RefundOutcome outcome = client.refundPayment("pay_1", 4L);

    ArgumentCaptor<RefundCreate> request = ArgumentCaptor.forClass(RefundCreate.class);
    verify(refundsApi).createRefundV1PaymentsPaymentIdRefundsPost(eq("pay_1"), request.capture());
    assertThat(request.getValue().getIdempotencyKey()).isEqualTo("refund-pay_1");
    assertThat(request.getValue().getAmountCents()).as("full refund").isNull();
    assertThat(outcome).isEqualTo(new RefundOutcome(RefundOutcome.Status.REFUNDED, "ref_1"));
  }

  @Test
  void refundPayment_nothingLeftToRefund_isAlreadyRefunded() {
    when(refundsApi.createRefundV1PaymentsPaymentIdRefundsPost(eq("pay_1"), any()))
        .thenThrow(httpError(HttpStatus.BAD_REQUEST, "refund_exceeds_payment"));

    assertThat(client.refundPayment("pay_1", 4L).status())
        .isEqualTo(RefundOutcome.Status.ALREADY_REFUNDED);
  }

  @Test
  void refundPayment_otherBadRequestsAndFailures_areErrors() {
    when(refundsApi.createRefundV1PaymentsPaymentIdRefundsPost(eq("pay_1"), any()))
        .thenThrow(httpError(HttpStatus.BAD_REQUEST, "payment_not_refundable"))
        .thenThrow(httpError(HttpStatus.NOT_FOUND, "not_found"))
        .thenThrow(new ResourceAccessException("Read timed out"));

    assertThat(client.refundPayment("pay_1", 4L).status()).isEqualTo(RefundOutcome.Status.ERROR);
    assertThat(client.refundPayment("pay_1", 4L).status()).isEqualTo(RefundOutcome.Status.ERROR);
    assertThat(client.refundPayment("pay_1", 4L).status()).isEqualTo(RefundOutcome.Status.ERROR);
  }

  @Test
  void errorCode_readsMockPayErrorBodies() {
    assertThat(PaymentServiceClient.errorCode("{\"error\":{\"code\":\"not_found\"}}"))
        .isEqualTo("not_found");
    assertThat(PaymentServiceClient.errorCode("{\"detail\":\"Invalid API key\"}")).isNull();
    assertThat(PaymentServiceClient.errorCode("not json")).isNull();
    assertThat(PaymentServiceClient.errorCode("")).isNull();
  }

  @Test
  void toCents_convertsDollarsToIntegerCents() {
    assertThat(PaymentServiceClient.toCents(new BigDecimal("12.50"))).isEqualTo(1250L);
    assertThat(PaymentServiceClient.toCents(new BigDecimal("50"))).isEqualTo(5000L);
    assertThat(PaymentServiceClient.toCents(new BigDecimal("0.01"))).isEqualTo(1L);
  }

  private static PaymentOut payment(String id, PaymentOut.StatusEnum status) {
    return new PaymentOut().id(id).status(status);
  }

  private static HttpClientErrorException httpError(HttpStatus status, String code) {
    byte[] body = ("{\"error\":{\"code\":\"" + code + "\"}}").getBytes(StandardCharsets.UTF_8);
    return HttpClientErrorException.create(
        status, status.getReasonPhrase(), new HttpHeaders(), body, StandardCharsets.UTF_8);
  }
}
