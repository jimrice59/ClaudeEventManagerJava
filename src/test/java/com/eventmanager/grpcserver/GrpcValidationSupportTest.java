package com.eventmanager.grpcserver;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.eventmanager.dto.VenueDto;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class GrpcValidationSupportTest {

  private static ValidatorFactory factory;
  private static Validator validator;

  @BeforeAll
  static void setUp() {
    factory = Validation.buildDefaultValidatorFactory();
    validator = factory.getValidator();
  }

  @AfterAll
  static void tearDown() {
    factory.close();
  }

  private static VenueDto validVenue() {
    return VenueDto.builder()
        .name("Garden")
        .address("4 Penn Plaza")
        .city("New York")
        .state("NY")
        .capacity(100)
        .build();
  }

  @Test
  void validate_validDto_doesNotThrow() {
    assertThatCode(() -> GrpcValidationSupport.validate(validator, validVenue()))
        .doesNotThrowAnyException();
  }

  @Test
  void validate_invalidDto_throwsWithEveryViolation() {
    VenueDto invalid = validVenue();
    invalid.setName(" ");
    invalid.setCapacity(-1);

    assertThatThrownBy(() -> GrpcValidationSupport.validate(validator, invalid))
        .isInstanceOfSatisfying(
            ConstraintViolationException.class,
            e ->
                org.assertj.core.api.Assertions.assertThat(e.getConstraintViolations())
                    .extracting(v -> v.getPropertyPath().toString())
                    .containsExactlyInAnyOrder("name", "capacity"));
  }
}
