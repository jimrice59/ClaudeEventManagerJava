package com.eventmanager.web;

import com.eventmanager.dto.TicketResponse;
import com.eventmanager.dto.PagedResponse;
import com.eventmanager.exception.PaymentServiceUnavailableException;
import com.eventmanager.exception.ReservationsUnavailableException;
import com.eventmanager.exception.TicketPaymentInProgressException;
import com.eventmanager.model.TicketStatus;
import com.eventmanager.service.TicketService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.List;

/**
 * Session-authenticated ticket actions for the Thymeleaf UI. There is no admin-only gate here —
 * same as the REST API's TicketController, ownership (not role) is what restricts
 * release/purchase/cancel, enforced inside TicketService. Business-rule failures
 * (IllegalArgumentException for a stale/invalid status or a missing/expired reservation hold,
 * AccessDeniedException for a ticket held or owned by someone else,
 * TicketPaymentInProgressException for a concurrent purchase attempt, and
 * PaymentServiceUnavailableException if the payment-service call itself fails) are caught here
 * and surfaced as a flash "errorMessage" rather than propagating to GlobalExceptionHandler, which
 * would otherwise render a raw JSON body instead of an HTML page.
 * <p>
 * The same goes for ReservationsUnavailableException, thrown by TicketHoldService when the hold
 * store (Redis) is unreachable or times out: reserve, release and purchase flash
 * {@link #RESERVATIONS_UNAVAILABLE_MESSAGE} and redirect where they normally would. GET /me can't
 * redirect (it would redirect to itself), so it renders the page with that message as a model
 * "errorMessage", an empty ticket list, and "ticketsUnavailable" set so the template doesn't claim
 * the user has no tickets. Cancel never reads Redis (a SOLD ticket has no hold), so it can't hit this.
 */
@Slf4j
@Controller
@RequestMapping("/ui/tickets")
@RequiredArgsConstructor
public class WebTicketController {

    /** Shown when TicketHoldService throws ReservationsUnavailableException; shared with WebEventController. */
    static final String RESERVATIONS_UNAVAILABLE_MESSAGE =
            "Reservations are temporarily unavailable, please try again in a moment.";

    private final TicketService ticketService;

    /** An empty page, for rendering a list page whose data couldn't be loaded. */
    static <T> PagedResponse<T> emptyPage(int page, int size) {
        return PagedResponse.<T>builder().content(List.of()).page(page).size(size)
                .totalElements(0).totalPages(0).last(true).build();
    }

    @GetMapping("/me")
    public String myTickets(@RequestParam(defaultValue = "0") int page,
                            @RequestParam(defaultValue = "20") int size,
                            Model model) {
        log.debug("Received request for current user's tickets: page={}, size={} (web UI)", page, size);
        try {
            model.addAttribute("tickets", ticketService.getMyTickets(page, size));
        } catch (ReservationsUnavailableException ex) {
            log.warn("Could not load current user's tickets: {}", ex.getMessage());
            model.addAttribute("tickets", emptyPage(page, size));
            model.addAttribute("ticketsUnavailable", true);
            model.addAttribute("errorMessage", RESERVATIONS_UNAVAILABLE_MESSAGE);
        }
        return "tickets/my-tickets";
    }

    @PostMapping("/{id}/reserve")
    public String reserve(@PathVariable Long id, @RequestParam Long eventId, RedirectAttributes redirectAttrs) {
        log.debug("Received request to reserve ticket id={} for event id={} (web UI)", id, eventId);
        try {
            ticketService.reserveTicket(id);
            redirectAttrs.addFlashAttribute("successMessage",
                    "Ticket reserved! Find it under My Tickets to purchase or release it.");
        } catch (IllegalArgumentException | AccessDeniedException ex) {
            log.warn("Reserve failed for ticket id={}: {}", id, ex.getMessage());
            redirectAttrs.addFlashAttribute("errorMessage", ex.getMessage());
        } catch (ReservationsUnavailableException ex) {
            log.warn("Reserve failed for ticket id={}: {}", id, ex.getMessage());
            redirectAttrs.addFlashAttribute("errorMessage", RESERVATIONS_UNAVAILABLE_MESSAGE);
        }
        return "redirect:/ui/events/" + eventId;
    }

    @PostMapping("/{id}/release")
    public String release(@PathVariable Long id, RedirectAttributes redirectAttrs) {
        log.debug("Received request to release ticket id={} (web UI)", id);
        try {
            ticketService.releaseTicket(id);
            redirectAttrs.addFlashAttribute("successMessage", "Ticket released.");
        } catch (IllegalArgumentException | AccessDeniedException ex) {
            log.warn("Release failed for ticket id={}: {}", id, ex.getMessage());
            redirectAttrs.addFlashAttribute("errorMessage", ex.getMessage());
        } catch (ReservationsUnavailableException ex) {
            log.warn("Release failed for ticket id={}: {}", id, ex.getMessage());
            redirectAttrs.addFlashAttribute("errorMessage", RESERVATIONS_UNAVAILABLE_MESSAGE);
        }
        return "redirect:/ui/tickets/me";
    }

    @PostMapping("/{id}/purchase")
    public String purchase(@PathVariable Long id, @RequestParam String paymentToken,
                           RedirectAttributes redirectAttrs) {
        log.debug("Received request to purchase ticket id={} (web UI)", id);
        try {
            // No paymentRequestId from this form — TicketService generates one.
            TicketResponse result = ticketService.purchaseTicket(id, paymentToken, null);
            // A decline is not an exception: purchaseTicket returns normally with the ticket
            // moved back to AVAILABLE, so the outcome has to be read off the returned status.
            if (result.getStatus() == TicketStatus.SOLD) {
                redirectAttrs.addFlashAttribute("successMessage", "Ticket purchased!");
            } else {
                log.info("Purchase declined for ticket id={} (status now {})", id, result.getStatus());
                redirectAttrs.addFlashAttribute("errorMessage",
                        "Your payment was declined and the ticket has been released. "
                                + "Reserve it again to try a different payment method.");
            }
        } catch (IllegalArgumentException | AccessDeniedException | TicketPaymentInProgressException ex) {
            log.warn("Purchase failed for ticket id={}: {}", id, ex.getMessage());
            redirectAttrs.addFlashAttribute("errorMessage", ex.getMessage());
        } catch (PaymentServiceUnavailableException ex) {
            log.error("Purchase could not be confirmed for ticket id={}: {}", id, ex.getMessage());
            redirectAttrs.addFlashAttribute("errorMessage",
                    "We couldn't confirm your payment with the payment service, so your ticket is held as PAYING. "
                            + "It can't be retried or released from here — please contact support to resolve it.");
        } catch (ReservationsUnavailableException ex) {
            log.warn("Purchase failed for ticket id={}: {}", id, ex.getMessage());
            redirectAttrs.addFlashAttribute("errorMessage", RESERVATIONS_UNAVAILABLE_MESSAGE);
        }
        return "redirect:/ui/tickets/me";
    }

    @PostMapping("/{id}/cancel")
    public String cancel(@PathVariable Long id, RedirectAttributes redirectAttrs) {
        log.debug("Received request to cancel ticket id={} (web UI)", id);
        try {
            ticketService.cancelTicket(id);
            redirectAttrs.addFlashAttribute("successMessage", "Ticket cancelled.");
        } catch (IllegalArgumentException | AccessDeniedException ex) {
            log.warn("Cancel failed for ticket id={}: {}", id, ex.getMessage());
            redirectAttrs.addFlashAttribute("errorMessage", ex.getMessage());
        }
        return "redirect:/ui/tickets/me";
    }
}
