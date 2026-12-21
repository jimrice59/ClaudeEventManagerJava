package com.eventmanager.controller;

import com.eventmanager.dto.PagedResponse;
import com.eventmanager.dto.PurchaseTicketRequest;
import com.eventmanager.dto.TicketResponse;
import com.eventmanager.dto.TicketTransactionResponse;
import com.eventmanager.service.TicketService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/**
 * Tickets are created and deleted only as a side effect of event creation/deletion (see
 * EventService.createEvent / deleteEvent) — there is no external create or delete operation for
 * individual tickets. There is also no generic "set status" operation: each valid transition
 * (reserve, release, purchase, cancel) has its own dedicated endpoint, with its status and
 * ownership rules enforced in TicketService. Reserve and release are Redis holds that expire on
 * their own (RESERVED is never stored in Postgres); purchase and cancel are the only transitions
 * that write the ticket row.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/tickets")
@RequiredArgsConstructor
@Tag(
    name = "Tickets",
    description =
        "Read tickets and reserve/release/purchase/cancel them; tickets themselves are created and deleted only via their event")
public class TicketController {

  private final TicketService ticketService;

  @Operation(
      summary = "Get ticket by ID",
      description =
          "Checks Redis for a live reservation hold first, then reads Postgres. While the "
              + "ticket is held it is reported as RESERVED with the holder's userId and "
              + "holdExpiresAt (Postgres still stores it as AVAILABLE). Not cached, since a cached "
              + "answer would outlive the hold.")
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description = "Ticket found",
        content = @Content(schema = @Schema(implementation = TicketResponse.class))),
    @ApiResponse(responseCode = "404", description = "Ticket not found", content = @Content),
    @ApiResponse(
        responseCode = "503",
        description = "Reservation store (Redis) unavailable",
        content = @Content)
  })
  @GetMapping("/{id}")
  public ResponseEntity<TicketResponse> getTicketById(
      @Parameter(description = "Ticket ID") @PathVariable Long id) {
    log.debug("Received request to get ticket id={}", id);
    return ResponseEntity.ok(ticketService.getTicketById(id));
  }

  @Operation(
      summary = "List my tickets",
      security = @SecurityRequirement(name = "bearerAuth"),
      description =
          "Requires authentication. Returns a paginated page of every ticket the caller "
              + "(resolved from the JWT) currently holds in Redis (reported as RESERVED, with "
              + "holdExpiresAt) or owns in Postgres (PAYING or SOLD), across all events, ordered by "
              + "ticket id. There is no way to list another user's tickets — only the caller's own "
              + "JWT user id is ever used.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Page of the caller's tickets (may be empty)"),
    @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content),
    @ApiResponse(
        responseCode = "503",
        description = "Reservation store (Redis) unavailable",
        content = @Content)
  })
  @GetMapping("/me")
  @PreAuthorize("isAuthenticated()")
  public ResponseEntity<PagedResponse<TicketResponse>> getMyTickets(
      @Parameter(description = "Page number, 0-based") @RequestParam(defaultValue = "0") int page,
      @Parameter(description = "Page size (1-100)") @RequestParam(defaultValue = "20") int size) {
    log.debug("Received request for current user's tickets: page={}, size={}", page, size);
    return ResponseEntity.ok(ticketService.getMyTickets(page, size));
  }

  @Operation(
      summary = "List my ticket transactions",
      security = @SecurityRequirement(name = "bearerAuth"),
      description =
          "Requires authentication. A paginated page of the caller's purchases, declined "
              + "payments, and cancellations, newest first. operationDate carries a UTC offset. "
              + "The payment service's idempotency token is never included.")
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description = "Page of the caller's transactions (may be empty)"),
    @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content)
  })
  @GetMapping("/me/transactions")
  @PreAuthorize("isAuthenticated()")
  public ResponseEntity<PagedResponse<TicketTransactionResponse>> getMyTransactions(
      @Parameter(description = "Page number, 0-based") @RequestParam(defaultValue = "0") int page,
      @Parameter(description = "Page size (1-100)") @RequestParam(defaultValue = "20") int size) {
    log.debug("Received request for current user's transactions: page={}, size={}", page, size);
    return ResponseEntity.ok(ticketService.getMyTransactions(page, size));
  }

  @Operation(
      summary = "Reserve a ticket",
      security = @SecurityRequirement(name = "bearerAuth"),
      description =
          "Requires authentication (any role). The ticket must be AVAILABLE and not already "
              + "held. Places a Redis hold for the caller (from the JWT) that expires on its own "
              + "after the configured hold TTL; Postgres is not written. The response shows RESERVED "
              + "and holdExpiresAt. Of concurrent reserves of one ticket, exactly one wins.")
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description = "Ticket reserved",
        content = @Content(schema = @Schema(implementation = TicketResponse.class))),
    @ApiResponse(
        responseCode = "400",
        description = "Ticket is not AVAILABLE, or is already held",
        content = @Content),
    @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content),
    @ApiResponse(responseCode = "404", description = "Ticket not found", content = @Content),
    @ApiResponse(
        responseCode = "503",
        description = "Reservation store (Redis) unavailable",
        content = @Content)
  })
  @PostMapping("/{id}/reserve")
  @PreAuthorize("isAuthenticated()")
  public ResponseEntity<TicketResponse> reserveTicket(
      @Parameter(description = "Ticket ID") @PathVariable Long id) {
    log.debug("Received request to reserve ticket id={}", id);
    return ResponseEntity.ok(ticketService.reserveTicket(id));
  }

  @Operation(
      summary = "Release a reserved ticket",
      security = @SecurityRequirement(name = "bearerAuth"),
      description =
          "Requires authentication (any role). Deletes the caller's Redis hold on the "
              + "ticket, making it available to reserve again; Postgres is not written. A hold "
              + "also expires on its own after the configured hold TTL.")
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description = "Ticket released",
        content = @Content(schema = @Schema(implementation = TicketResponse.class))),
    @ApiResponse(
        responseCode = "400",
        description = "Ticket is not held (or the hold already expired)",
        content = @Content),
    @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content),
    @ApiResponse(
        responseCode = "403",
        description = "Ticket is held by a different user",
        content = @Content),
    @ApiResponse(responseCode = "404", description = "Ticket not found", content = @Content),
    @ApiResponse(
        responseCode = "503",
        description = "Reservation store (Redis) unavailable",
        content = @Content)
  })
  @PostMapping("/{id}/release")
  @PreAuthorize("isAuthenticated()")
  public ResponseEntity<TicketResponse> releaseTicket(
      @Parameter(description = "Ticket ID") @PathVariable Long id) {
    log.debug("Received request to release ticket id={}", id);
    return ResponseEntity.ok(ticketService.releaseTicket(id));
  }

  @Operation(
      summary = "Purchase a reserved ticket",
      security = @SecurityRequirement(name = "bearerAuth"),
      description =
          "Requires authentication (any role). The ticket must be AVAILABLE in Postgres and "
              + "currently held (reserved) by the caller in Redis (from the JWT). Charges "
              + "request.paymentToken (a tokenized payment-method reference, never raw card data) "
              + "via the MockPay payment service (REST): moves the ticket to PAYING first (owned by the "
              + "caller) and then deletes the hold, then to SOLD "
              + "on approval (recording a PURCHASE ticket operation) or back to AVAILABLE on decline "
              + "(recording a PAYMENT_DECLINED ticket operation). Optionally accepts "
              + "request.paymentRequestId as an idempotency key for the payment-service call; if "
              + "omitted, one is generated. The response's paymentRequestId can be used later to "
              + "query the payment service for status.")
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description = "Ticket purchased or payment declined (check status)",
        content = @Content(schema = @Schema(implementation = TicketResponse.class))),
    @ApiResponse(
        responseCode = "400",
        description =
            "Validation error, the ticket is not AVAILABLE, or the "
                + "caller has no hold on it (e.g. the hold expired)",
        content = @Content),
    @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content),
    @ApiResponse(
        responseCode = "403",
        description = "Ticket is held by a different user",
        content = @Content),
    @ApiResponse(responseCode = "404", description = "Ticket not found", content = @Content),
    @ApiResponse(
        responseCode = "409",
        description =
            "A purchase attempt is already in progress for this ticket (status is PAYING)",
        content = @Content),
    @ApiResponse(
        responseCode = "502",
        description =
            "The payment service call itself failed (timeout or connection error); "
                + "the ticket remains PAYING — retry a status query using the paymentRequestId rather than purchasing again",
        content = @Content)
  })
  @PostMapping("/{id}/purchase")
  @PreAuthorize("isAuthenticated()")
  public ResponseEntity<TicketResponse> purchaseTicket(
      @Parameter(description = "Ticket ID") @PathVariable Long id,
      @Valid @RequestBody PurchaseTicketRequest request) {
    log.debug("Received request to purchase ticket id={}", id);
    return ResponseEntity.ok(
        ticketService.purchaseTicket(id, request.getPaymentToken(), request.getPaymentRequestId()));
  }

  @Operation(
      summary = "Cancel a purchased ticket",
      security = @SecurityRequirement(name = "bearerAuth"),
      description =
          "Requires authentication (any role). The ticket must currently be SOLD and the "
              + "caller must be the same user who purchased it (from the JWT). Refunds the "
              + "purchase in full through the MockPay payment service (keyed by its payment id, so "
              + "retrying can't refund twice), then moves the ticket back to AVAILABLE, clears its "
              + "owner, and records a CANCEL ticket operation carrying the refund id. A simulated "
              + "purchase has nothing to refund. If the refund fails the ticket stays SOLD (502).")
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description = "Ticket cancelled",
        content = @Content(schema = @Schema(implementation = TicketResponse.class))),
    @ApiResponse(
        responseCode = "400",
        description = "Ticket is not currently SOLD",
        content = @Content),
    @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content),
    @ApiResponse(
        responseCode = "403",
        description = "Ticket was purchased by a different user",
        content = @Content),
    @ApiResponse(responseCode = "404", description = "Ticket not found", content = @Content),
    @ApiResponse(
        responseCode = "502",
        description = "The payment service did not refund the purchase; the ticket is still SOLD",
        content = @Content)
  })
  @PostMapping("/{id}/cancel")
  @PreAuthorize("isAuthenticated()")
  public ResponseEntity<TicketResponse> cancelTicket(
      @Parameter(description = "Ticket ID") @PathVariable Long id) {
    log.debug("Received request to cancel ticket id={}", id);
    return ResponseEntity.ok(ticketService.cancelTicket(id));
  }
}
