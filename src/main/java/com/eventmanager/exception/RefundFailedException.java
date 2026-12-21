package com.eventmanager.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

/**
 * Thrown by {@code TicketService.cancelTicket} when MockPay doesn't refund the purchase (timeout,
 * connection failure, or an HTTP error such as 401, 404 or 5xx). The ticket is left {@code SOLD}
 * and still belongs to the buyer, so nothing is lost: cancelling again retries the refund with the
 * same idempotency key, which can't refund twice. 502 signals a failure in an upstream dependency,
 * not a problem with the request itself.
 */
@ResponseStatus(HttpStatus.BAD_GATEWAY)
public class RefundFailedException extends RuntimeException {

  public RefundFailedException(Long ticketId) {
    super(
        "The payment service did not refund ticket "
            + ticketId
            + "; it is still SOLD to you. Try cancelling again later.");
  }
}
