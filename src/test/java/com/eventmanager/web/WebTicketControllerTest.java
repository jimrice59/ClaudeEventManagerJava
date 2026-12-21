package com.eventmanager.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.eventmanager.dto.PagedResponse;
import com.eventmanager.dto.TicketResponse;
import com.eventmanager.exception.PaymentServiceUnavailableException;
import com.eventmanager.exception.RefundFailedException;
import com.eventmanager.exception.ReservationsUnavailableException;
import com.eventmanager.exception.TicketPaymentInProgressException;
import com.eventmanager.model.TicketStatus;
import com.eventmanager.service.TicketService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.ui.ExtendedModelMap;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;

/**
 * Unit tests for the Thymeleaf ticket handlers' outcome mapping — that a declined payment (which
 * TicketService returns normally, not as an exception) is not reported as a successful purchase,
 * and that a hold-store (Redis) outage becomes a flash/model "errorMessage" rather than propagating
 * to GlobalExceptionHandler's JSON 503.
 */
@ExtendWith(MockitoExtension.class)
class WebTicketControllerTest {

  @Mock private TicketService ticketService;

  private WebTicketController controller;
  private RedirectAttributesModelMap redirectAttrs;

  @BeforeEach
  void setUp() {
    controller = new WebTicketController(ticketService);
    redirectAttrs = new RedirectAttributesModelMap();
  }

  private static TicketResponse ticketWithStatus(TicketStatus status) {
    return TicketResponse.builder().id(1L).status(status).build();
  }

  @Test
  void purchase_flashesSuccessWhenPaymentApproved() {
    when(ticketService.purchaseTicket(1L, "tok", null))
        .thenReturn(ticketWithStatus(TicketStatus.SOLD));

    String view = controller.purchase(1L, "tok", redirectAttrs);

    assertThat(view).isEqualTo("redirect:/ui/tickets/me");
    assertThat(redirectAttrs.getFlashAttributes().get("successMessage"))
        .isEqualTo("Ticket purchased!");
    assertThat(redirectAttrs.getFlashAttributes()).doesNotContainKey("errorMessage");
  }

  @Test
  void purchase_flashesErrorNotSuccessWhenPaymentDeclined() {
    when(ticketService.purchaseTicket(1L, "tok", null))
        .thenReturn(ticketWithStatus(TicketStatus.AVAILABLE));

    String view = controller.purchase(1L, "tok", redirectAttrs);

    assertThat(view).isEqualTo("redirect:/ui/tickets/me");
    assertThat(redirectAttrs.getFlashAttributes()).doesNotContainKey("successMessage");
    assertThat((String) redirectAttrs.getFlashAttributes().get("errorMessage"))
        .contains("declined");
  }

  @Test
  void purchase_flashesErrorWhenPaymentServiceUnavailable() {
    when(ticketService.purchaseTicket(1L, "tok", null))
        .thenThrow(new PaymentServiceUnavailableException(1L, "req-1"));

    controller.purchase(1L, "tok", redirectAttrs);

    assertThat(redirectAttrs.getFlashAttributes()).doesNotContainKey("successMessage");
    assertThat((String) redirectAttrs.getFlashAttributes().get("errorMessage")).contains("PAYING");
  }

  @Test
  void purchase_flashesServiceMessageWhenPaymentAlreadyInProgress() {
    TicketPaymentInProgressException ex = new TicketPaymentInProgressException(1L);
    when(ticketService.purchaseTicket(1L, "tok", null)).thenThrow(ex);

    controller.purchase(1L, "tok", redirectAttrs);

    assertThat(redirectAttrs.getFlashAttributes().get("errorMessage")).isEqualTo(ex.getMessage());
  }

  private static ReservationsUnavailableException redisDown() {
    return new ReservationsUnavailableException(
        new QueryTimeoutException("Redis command timed out"));
  }

  @Test
  void reserve_flashesFriendlyMessageWhenRedisUnavailable() {
    when(ticketService.reserveTicket(1L)).thenThrow(redisDown());

    String view = controller.reserve(1L, 7L, redirectAttrs);

    assertThat(view).isEqualTo("redirect:/ui/events/7");
    assertThat(redirectAttrs.getFlashAttributes()).doesNotContainKey("successMessage");
    assertThat(redirectAttrs.getFlashAttributes().get("errorMessage"))
        .isEqualTo(WebTicketController.RESERVATIONS_UNAVAILABLE_MESSAGE);
  }

  @Test
  void release_flashesFriendlyMessageWhenRedisUnavailable() {
    when(ticketService.releaseTicket(1L)).thenThrow(redisDown());

    String view = controller.release(1L, redirectAttrs);

    assertThat(view).isEqualTo("redirect:/ui/tickets/me");
    assertThat(redirectAttrs.getFlashAttributes()).doesNotContainKey("successMessage");
    assertThat(redirectAttrs.getFlashAttributes().get("errorMessage"))
        .isEqualTo(WebTicketController.RESERVATIONS_UNAVAILABLE_MESSAGE);
  }

  @Test
  void purchase_flashesFriendlyMessageWhenRedisUnavailable() {
    when(ticketService.purchaseTicket(1L, "tok", null)).thenThrow(redisDown());

    String view = controller.purchase(1L, "tok", redirectAttrs);

    assertThat(view).isEqualTo("redirect:/ui/tickets/me");
    assertThat(redirectAttrs.getFlashAttributes()).doesNotContainKey("successMessage");
    assertThat(redirectAttrs.getFlashAttributes().get("errorMessage"))
        .isEqualTo(WebTicketController.RESERVATIONS_UNAVAILABLE_MESSAGE);
  }

  @Test
  void myTickets_rendersPageWithErrorWhenRedisUnavailable() {
    when(ticketService.getMyTickets(0, 20)).thenThrow(redisDown());
    ExtendedModelMap model = new ExtendedModelMap();

    String view = controller.myTickets(0, 20, model);

    assertThat(view).isEqualTo("tickets/my-tickets");
    assertThat(model.get("errorMessage"))
        .isEqualTo(WebTicketController.RESERVATIONS_UNAVAILABLE_MESSAGE);
    assertThat(model.get("ticketsUnavailable")).isEqualTo(true);
    assertThat(((PagedResponse<?>) model.get("tickets")).getContent()).isEmpty();
  }

  @Test
  void cancel_flashesSuccessWhenCancelledAndRefunded() {
    when(ticketService.cancelTicket(1L)).thenReturn(ticketWithStatus(TicketStatus.AVAILABLE));

    String view = controller.cancel(1L, redirectAttrs);

    assertThat(view).isEqualTo("redirect:/ui/tickets/me");
    assertThat(redirectAttrs.getFlashAttributes().get("successMessage"))
        .isEqualTo("Ticket cancelled and refunded.");
  }

  @Test
  void cancel_flashesErrorWhenTheRefundFails() {
    when(ticketService.cancelTicket(1L)).thenThrow(new RefundFailedException(1L));

    String view = controller.cancel(1L, redirectAttrs);

    assertThat(view).isEqualTo("redirect:/ui/tickets/me");
    assertThat(redirectAttrs.getFlashAttributes()).doesNotContainKey("successMessage");
    assertThat((String) redirectAttrs.getFlashAttributes().get("errorMessage"))
        .contains("still SOLD");
  }
}
