package com.eventmanager.exception;

import static org.assertj.core.api.Assertions.assertThat;

import com.eventmanager.exception.GlobalExceptionHandler.ErrorResponse;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

class GlobalExceptionHandlerTest {

  private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

  /** Only used to build a {@link MethodParameter} for the Spring MVC exceptions. */
  @SuppressWarnings("unused")
  private void sample(Long id) {}

  private static MethodParameter parameter() throws NoSuchMethodException {
    Method method = GlobalExceptionHandlerTest.class.getDeclaredMethod("sample", Long.class);
    return new MethodParameter(method, 0);
  }

  private static void assertError(
      ResponseEntity<ErrorResponse> response, HttpStatus status, String message) {
    assertThat(response.getStatusCode()).isEqualTo(status);
    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody().status()).isEqualTo(status.value());
    assertThat(response.getBody().message()).isEqualTo(message);
  }

  @Test
  void handleNotFound_returns404WithTheExceptionMessage() {
    ResourceNotFoundException ex = new ResourceNotFoundException("Event", "id", 42L);

    assertError(handler.handleNotFound(ex), HttpStatus.NOT_FOUND, ex.getMessage());
  }

  @Test
  void handleAccessDenied_returns403WithAGenericMessage() {
    assertError(
        handler.handleAccessDenied(new AccessDeniedException("ticket 5 belongs to user 9")),
        HttpStatus.FORBIDDEN,
        "Access denied");
  }

  @Test
  void handlePaymentInProgress_returns409() {
    TicketPaymentInProgressException ex = new TicketPaymentInProgressException(5L);

    assertError(handler.handlePaymentInProgress(ex), HttpStatus.CONFLICT, ex.getMessage());
  }

  @Test
  void handleNoTicketsAvailable_returns409() {
    NoTicketsAvailableException ex = new NoTicketsAvailableException(1L);

    assertError(handler.handleNoTicketsAvailable(ex), HttpStatus.CONFLICT, ex.getMessage());
  }

  @Test
  void handleReservationsUnavailable_returns503() {
    ReservationsUnavailableException ex =
        new ReservationsUnavailableException(new RuntimeException("redis down"));

    assertError(
        handler.handleReservationsUnavailable(ex), HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
  }

  @Test
  void handlePaymentServiceUnavailable_returns502() {
    PaymentServiceUnavailableException ex = new PaymentServiceUnavailableException(5L, "req-1");

    assertError(
        handler.handlePaymentServiceUnavailable(ex), HttpStatus.BAD_GATEWAY, ex.getMessage());
  }

  @Test
  void handleRefundFailed_returns502() {
    RefundFailedException ex = new RefundFailedException(5L);

    assertError(handler.handleRefundFailed(ex), HttpStatus.BAD_GATEWAY, ex.getMessage());
  }

  @Test
  void handleBadCredentials_returns401WithoutSayingWhichPartWasWrong() {
    assertError(
        handler.handleBadCredentials(new BadCredentialsException("no such user alice")),
        HttpStatus.UNAUTHORIZED,
        "Invalid username or password");
  }

  @Test
  void handleIllegalArgument_returns400WithTheExceptionMessage() {
    assertError(
        handler.handleIllegalArgument(new IllegalArgumentException("start is after end")),
        HttpStatus.BAD_REQUEST,
        "start is after end");
  }

  @Test
  void handleValidationErrors_returns400WithOneEntryPerField() throws Exception {
    BeanPropertyBindingResult binding = new BeanPropertyBindingResult(new Object(), "venue");
    binding.addError(new FieldError("venue", "name", "must not be blank"));
    binding.addError(new FieldError("venue", "capacity", "must be greater than 0"));

    ResponseEntity<Map<String, Object>> response =
        handler.handleValidationErrors(new MethodArgumentNotValidException(parameter(), binding));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(response.getBody())
        .containsEntry("status", 400)
        .containsEntry(
            "errors", Map.of("name", "must not be blank", "capacity", "must be greater than 0"))
        .containsKey("timestamp");
    assertThat(response.getBody().get("timestamp")).isInstanceOf(LocalDateTime.class);
  }

  @Test
  void handleTypeMismatch_namesTheParameterAndExpectedType() throws Exception {
    MethodArgumentTypeMismatchException ex =
        new MethodArgumentTypeMismatchException("abc", Long.class, "venueId", parameter(), null);

    assertError(
        handler.handleTypeMismatch(ex),
        HttpStatus.BAD_REQUEST,
        "Invalid value 'abc' for parameter 'venueId': expected Long");
  }

  @Test
  void handleTypeMismatch_dateParameter_addsAnIsoHint() throws Exception {
    MethodArgumentTypeMismatchException ex =
        new MethodArgumentTypeMismatchException(
            "June-1st", LocalDateTime.class, "start", parameter(), null);

    assertThat(handler.handleTypeMismatch(ex).getBody().message())
        .isEqualTo(
            "Invalid value 'June-1st' for parameter 'start': expected LocalDateTime"
                + " (ISO 8601, e.g. 2026-06-01T19:00:00)");
  }

  @Test
  void handleGeneral_returns500WithoutLeakingTheExceptionMessage() {
    assertError(
        handler.handleGeneral(new IllegalStateException("SELECT * FROM users failed")),
        HttpStatus.INTERNAL_SERVER_ERROR,
        "An unexpected error occurred");
  }
}
