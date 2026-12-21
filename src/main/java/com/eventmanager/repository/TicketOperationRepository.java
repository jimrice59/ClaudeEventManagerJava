package com.eventmanager.repository;

import com.eventmanager.model.TicketOperation;
import com.eventmanager.model.TicketOperationType;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TicketOperationRepository extends JpaRepository<TicketOperation, Long> {

  /**
   * Removes every operation logged against an event's tickets — called when the event is deleted.
   */
  void deleteByEventId(Long eventId);

  /**
   * A ticket's most recent operation of one type; {@code TicketService.cancelTicket} uses it to
   * find the PURCHASE whose payment to refund.
   */
  Optional<TicketOperation> findFirstByTicketIdAndOperationOrderByIdDesc(
      Long ticketId, TicketOperationType operation);

  /** One user's operations, paged; backs TicketService#getMyTransactions. */
  Page<TicketOperation> findByUserId(Long userId, Pageable pageable);
}
