import { useEffect, useState } from "react";
import { Link, useLocation, useNavigate, useParams } from "react-router";
import * as eventsApi from "../api/events";
import * as ticketsApi from "../api/tickets";
import { extractErrorMessage } from "../api/client";
import { ErrorBanner } from "../components/ErrorBanner";
import { TicketLabel } from "../components/TicketLabel";
import { formatTime, ticketLabelText } from "../utils/format";
import { useAuth } from "../context/useAuth";
import type { EventResponse, PagedResponse, TicketResponse } from "../types";

const TICKETS_PAGE_SIZE = 10;

export function EventDetailPage() {
  const { id } = useParams<{ id: string }>();
  const eventId = Number(id);
  const navigate = useNavigate();
  const location = useLocation();
  const { isAdmin, isAuthenticated } = useAuth();

  const [event, setEvent] = useState<EventResponse | null>(null);
  const [numAvailable, setNumAvailable] = useState<number | null>(null);
  const [availableTickets, setAvailableTickets] = useState<PagedResponse<TicketResponse> | null>(null);
  const [ticketsPage, setTicketsPage] = useState(0);
  const [error, setError] = useState<string | null>(null);
  const [successMessage, setSuccessMessage] = useState<string | null>(null);
  /** Why the count/list couldn't be loaded, e.g. the backend's 503 while reservations (Redis) are down. */
  const [ticketsError, setTicketsError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [ticketsLoading, setTicketsLoading] = useState(true);
  const [actionPending, setActionPending] = useState(false);

  async function loadEvent() {
    setLoading(true);
    setError(null);
    try {
      setEvent(await eventsApi.getEvent(eventId));
    } catch (err) {
      setError(extractErrorMessage(err));
    } finally {
      setLoading(false);
    }
  }

  /**
   * The available count and list both read reservation holds, so they fail together (503) when the
   * hold store is down while the event itself still loads. Never throws: a failure is shown in the
   * tickets section only.
   */
  async function loadTicketInfo() {
    setTicketsLoading(true);
    try {
      const [count, tickets] = await Promise.all([
        eventsApi.getNumAvailableTickets(eventId),
        ticketsApi.getAvailableTickets(eventId, ticketsPage, TICKETS_PAGE_SIZE),
      ]);
      setNumAvailable(count);
      setAvailableTickets(tickets);
      setTicketsError(null);
    } catch (err) {
      setNumAvailable(null);
      setAvailableTickets(null);
      setTicketsError(extractErrorMessage(err));
    } finally {
      setTicketsLoading(false);
    }
  }

  useEffect(() => {
    loadEvent();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [eventId]);

  useEffect(() => {
    loadTicketInfo();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [eventId, ticketsPage]);

  async function handleDelete() {
    if (!confirm("Delete this event? This cannot be undone.")) return;
    setActionPending(true);
    setError(null);
    try {
      await eventsApi.deleteEvent(eventId);
      navigate("/events", { replace: true });
    } catch (err) {
      setError(extractErrorMessage(err));
      setActionPending(false);
    }
  }

  /** Shared by both reserve buttons: run the reservation, then refresh the count and list. */
  async function runReservation(reserve: () => Promise<TicketResponse>) {
    setActionPending(true);
    setError(null);
    setSuccessMessage(null);
    try {
      const ticket = await reserve();
      setSuccessMessage(
        `${ticketLabelText(ticket.id, ticket.description)} reserved` +
          (ticket.holdExpiresAt ? ` until ${formatTime(ticket.holdExpiresAt)}` : "") +
          `! Find it under My Tickets to purchase or release it before then.`,
      );
    } catch (err) {
      setError(extractErrorMessage(err));
    } finally {
      // Refresh on failure too: a 400/409 usually means someone else just took the ticket(s),
      // so the list and count on screen are stale either way.
      await loadTicketInfo();
      setActionPending(false);
    }
  }

  function handleReserve(ticketId: number) {
    return runReservation(() => ticketsApi.reserveTicket(ticketId));
  }

  function handleReserveAvailable() {
    return runReservation(() => ticketsApi.reserveAvailableTicket(eventId));
  }

  if (loading) return <p>Loading...</p>;
  if (!event) return <ErrorBanner message={error ?? "Event not found."} />;

  return (
    <div className="card detail-card">
      <div className="page-header">
        <h1>{event.name}</h1>
        {isAdmin && (
          <div className="button-row">
            <Link to={`/events/${event.id}/edit`} className="button">
              Edit
            </Link>
            <button onClick={handleDelete} disabled={actionPending} className="button danger">
              Delete
            </button>
          </div>
        )}
      </div>

      <ErrorBanner message={error} />
      {successMessage && <div className="success-banner">{successMessage}</div>}

      {event.description && <p>{event.description}</p>}
      <dl className="detail-grid">
        <dt>Date</dt>
        <dd>{new Date(event.eventDate).toLocaleString()}</dd>
        <dt>Venue</dt>
        <dd>
          {event.venue.name} &mdash; {event.venue.city}, {event.venue.state}
        </dd>
        <dt>Ticket price</dt>
        <dd>${event.ticketPrice.toFixed(2)}</dd>
        <dt>Tickets total</dt>
        <dd>{event.ticketsTotal}</dd>
        <dt>Available now</dt>
        <dd>{numAvailable ?? "—"}</dd>
        <dt>Performers</dt>
        <dd>
          {event.performers.length === 0
            ? "None"
            : event.performers.map((p) => p.name).join(", ")}
        </dd>
      </dl>

      <div className="page-header">
        <h2>Available Tickets</h2>
        {!ticketsError && numAvailable !== 0 &&
          (isAuthenticated ? (
            <button onClick={handleReserveAvailable} disabled={actionPending} className="button">
              Reserve available ticket
            </button>
          ) : (
            <Link to="/login" state={{ from: location }} className="button">
              Log in to reserve
            </Link>
          ))}
      </div>
      {ticketsError ? (
        <ErrorBanner message={ticketsError} />
      ) : !availableTickets || availableTickets.content.length === 0 ? (
        <p className="muted">{ticketsLoading ? "Loading tickets..." : "No tickets currently available."}</p>
      ) : (
        <>
          <ul className="ticket-list">
            {availableTickets.content.map((ticket) => (
              <li key={ticket.id}>
                <TicketLabel id={ticket.id} description={ticket.description} />
                {isAuthenticated ? (
                  <button onClick={() => handleReserve(ticket.id)} disabled={actionPending} className="button small">
                    Reserve
                  </button>
                ) : (
                  <Link to="/login" state={{ from: location }} className="button small">
                    Log in to reserve
                  </Link>
                )}
              </li>
            ))}
          </ul>
          <div className="pagination">
            <button
              onClick={() => setTicketsPage((p) => p - 1)}
              disabled={ticketsPage === 0 || ticketsLoading}
              className="button small"
            >
              Previous
            </button>
            <span className="muted">
              Page {availableTickets.page + 1} of {Math.max(availableTickets.totalPages, 1)}
            </span>
            <button
              onClick={() => setTicketsPage((p) => p + 1)}
              disabled={availableTickets.last || ticketsLoading}
              className="button small"
            >
              Next
            </button>
          </div>
        </>
      )}
    </div>
  );
}
