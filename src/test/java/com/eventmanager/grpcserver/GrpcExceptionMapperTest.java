package com.eventmanager.grpcserver;

import static org.assertj.core.api.Assertions.assertThat;

import com.eventmanager.dto.VenueDto;
import com.eventmanager.exception.NoTicketsAvailableException;
import com.eventmanager.exception.PaymentServiceUnavailableException;
import com.eventmanager.exception.RefundFailedException;
import com.eventmanager.exception.ReservationsUnavailableException;
import com.eventmanager.exception.ResourceNotFoundException;
import com.eventmanager.exception.TicketPaymentInProgressException;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.time.format.DateTimeParseException;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.security.access.AccessDeniedException;

class GrpcExceptionMapperTest {

  static Stream<Arguments> mappings() {
    return Stream.of(
        Arguments.of(new GrpcUnauthenticatedException(), Status.Code.UNAUTHENTICATED),
        Arguments.of(new ResourceNotFoundException("Event", "id", 1L), Status.Code.NOT_FOUND),
        Arguments.of(new NumberFormatException("abc"), Status.Code.INVALID_ARGUMENT),
        Arguments.of(new TicketPaymentInProgressException(1L), Status.Code.FAILED_PRECONDITION),
        Arguments.of(new NoTicketsAvailableException(1L), Status.Code.FAILED_PRECONDITION),
        Arguments.of(
            new ReservationsUnavailableException(new RuntimeException("down")),
            Status.Code.UNAVAILABLE),
        Arguments.of(new PaymentServiceUnavailableException(1L, "req"), Status.Code.UNAVAILABLE),
        Arguments.of(new RefundFailedException(1L), Status.Code.UNAVAILABLE),
        Arguments.of(
            new IllegalArgumentException("wrong status"), Status.Code.FAILED_PRECONDITION));
  }

  @ParameterizedTest
  @MethodSource("mappings")
  void toStatusRuntimeException_mapsToTheExpectedCodeAndKeepsTheMessage(
      Exception e, Status.Code expected) {
    StatusRuntimeException mapped = GrpcExceptionMapper.toStatusRuntimeException(e);

    assertThat(mapped.getStatus().getCode()).isEqualTo(expected);
    assertThat(mapped.getStatus().getDescription()).contains(e.getMessage());
  }

  @Test
  void toStatusRuntimeException_accessDenied_isPermissionDeniedWithAGenericMessage() {
    StatusRuntimeException mapped =
        GrpcExceptionMapper.toStatusRuntimeException(new AccessDeniedException("owner is 9"));

    assertThat(mapped.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(mapped.getStatus().getDescription()).isEqualTo("Access denied");
  }

  @Test
  void toStatusRuntimeException_badDate_isInvalidArgumentWithAnIsoHint() {
    DateTimeParseException e =
        new DateTimeParseException("Text 'June-1st' could not be parsed", "June-1st", 0);

    StatusRuntimeException mapped = GrpcExceptionMapper.toStatusRuntimeException(e);

    assertThat(mapped.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
    assertThat(mapped.getStatus().getDescription()).contains("ISO-8601");
  }

  @Test
  void toStatusRuntimeException_constraintViolations_listEachField() {
    try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
      Validator validator = factory.getValidator();
      VenueDto invalid = VenueDto.builder().address("a").city("c").state("s").build();
      ConstraintViolationException e =
          new ConstraintViolationException(validator.validate(invalid));

      StatusRuntimeException mapped = GrpcExceptionMapper.toStatusRuntimeException(e);

      assertThat(mapped.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
      assertThat(mapped.getStatus().getDescription()).startsWith("name: ");
    }
  }

  @Test
  void toStatusRuntimeException_unexpected_isInternalWithoutLeakingTheMessage() {
    StatusRuntimeException mapped =
        GrpcExceptionMapper.toStatusRuntimeException(new IllegalStateException("db password"));

    assertThat(mapped.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(mapped.getStatus().getDescription()).isEqualTo("An unexpected error occurred");
  }
}
