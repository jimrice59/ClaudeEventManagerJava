package com.eventmanager.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.eventmanager.payment.mockpay.api.PaymentsApi;
import com.eventmanager.payment.mockpay.model.PaymentCreate;
import com.eventmanager.payment.mockpay.model.PaymentOut;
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

  private PaymentServiceProperties properties;
  private PaymentServiceClient client;

  @BeforeEach
  void setUp() {
    properties = new PaymentServiceProperties();
    client = new PaymentServiceClient(paymentsApi, properties);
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
