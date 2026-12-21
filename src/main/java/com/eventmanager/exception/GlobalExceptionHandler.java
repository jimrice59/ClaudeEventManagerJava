package com.eventmanager.exception;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

  @ExceptionHandler(ResourceNotFoundException.class)
  public ResponseEntity<ErrorResponse> handleNotFound(ResourceNotFoundException ex) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND)
        .body(new ErrorResponse(HttpStatus.NOT_FOUND.value(), ex.getMessage()));
  }

  @ExceptionHandler(AccessDeniedException.class)
  public ResponseEntity<ErrorResponse> handleAccessDenied(AccessDeniedException ex) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN)
        .body(new ErrorResponse(HttpStatus.FORBIDDEN.value(), "Access denied"));
  }

  @ExceptionHandler(TicketPaymentInProgressException.class)
  public ResponseEntity<ErrorResponse> handlePaymentInProgress(
      TicketPaymentInProgressException ex) {
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .body(new ErrorResponse(HttpStatus.CONFLICT.value(), ex.getMessage()));
  }

  @ExceptionHandler(NoTicketsAvailableException.class)
  public ResponseEntity<ErrorResponse> handleNoTicketsAvailable(NoTicketsAvailableException ex) {
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .body(new ErrorResponse(HttpStatus.CONFLICT.value(), ex.getMessage()));
  }

  /**
   * The hold store (Redis) is unreachable: reservations fail closed. See
   * ReservationsUnavailableException.
   */
  @ExceptionHandler(ReservationsUnavailableException.class)
  public ResponseEntity<ErrorResponse> handleReservationsUnavailable(
      ReservationsUnavailableException ex) {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .body(new ErrorResponse(HttpStatus.SERVICE_UNAVAILABLE.value(), ex.getMessage()));
  }

  @ExceptionHandler(PaymentServiceUnavailableException.class)
  public ResponseEntity<ErrorResponse> handlePaymentServiceUnavailable(
      PaymentServiceUnavailableException ex) {
    return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
        .body(new ErrorResponse(HttpStatus.BAD_GATEWAY.value(), ex.getMessage()));
  }

  @ExceptionHandler(RefundFailedException.class)
  public ResponseEntity<ErrorResponse> handleRefundFailed(RefundFailedException ex) {
    return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
        .body(new ErrorResponse(HttpStatus.BAD_GATEWAY.value(), ex.getMessage()));
  }

  @ExceptionHandler(BadCredentialsException.class)
  public ResponseEntity<ErrorResponse> handleBadCredentials(BadCredentialsException ex) {
    return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
        .body(new ErrorResponse(HttpStatus.UNAUTHORIZED.value(), "Invalid username or password"));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ErrorResponse> handleIllegalArgument(IllegalArgumentException ex) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
        .body(new ErrorResponse(HttpStatus.BAD_REQUEST.value(), ex.getMessage()));
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  public ResponseEntity<Map<String, Object>> handleValidationErrors(
      MethodArgumentNotValidException ex) {
    Map<String, String> fieldErrors = new HashMap<>();
    ex.getBindingResult()
        .getAllErrors()
        .forEach(error -> {
          String field = ((FieldError) error).getField();
          fieldErrors.put(field, error.getDefaultMessage());
        });
    Map<String, Object> body = new HashMap<>();
    body.put("status", HttpStatus.BAD_REQUEST.value());
    body.put("errors", fieldErrors);
    body.put("timestamp", LocalDateTime.now(ZoneId.systemDefault()));
    return ResponseEntity.badRequest().body(body);
  }

  /**
   * A query/path parameter that can't be converted to its declared type — e.g. {@code GET
   * /api/v1/events?start=June-1st} or {@code ?venueId=abc}. Client input error, so 400; without
   * this it fell through to the generic handler below as a 500.
   */
  @ExceptionHandler(MethodArgumentTypeMismatchException.class)
  public ResponseEntity<ErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
    String expected =
        ex.getRequiredType() != null ? ex.getRequiredType().getSimpleName() : "a valid value";
    String hint =
        java.time.temporal.Temporal.class.isAssignableFrom(
                ex.getRequiredType() != null ? ex.getRequiredType() : Object.class)
            ? " (ISO 8601, e.g. 2026-06-01T19:00:00)"
            : "";
    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
        .body(
            new ErrorResponse(
                HttpStatus.BAD_REQUEST.value(),
                "Invalid value '"
                    + ex.getValue()
                    + "' for parameter '"
                    + ex.getName()
                    + "': expected "
                    + expected
                    + hint));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ErrorResponse> handleGeneral(Exception ex) {
    log.error("Unhandled exception", ex);
    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
        .body(
            new ErrorResponse(
                HttpStatus.INTERNAL_SERVER_ERROR.value(), "An unexpected error occurred"));
  }

  public record ErrorResponse(int status, String message) {
    public LocalDateTime timestamp() {
      return LocalDateTime.now(ZoneId.systemDefault());
    }
  }
}
