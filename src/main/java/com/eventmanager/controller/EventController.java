package com.eventmanager.controller;

import com.eventmanager.dto.EventRequest;
import com.eventmanager.dto.EventResponse;
import com.eventmanager.dto.PagedResponse;
import com.eventmanager.dto.TicketResponse;
import com.eventmanager.dto.UpdateEventRequest;
import com.eventmanager.service.EventSearchCriteria;
import com.eventmanager.service.EventService;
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
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;

@Slf4j
@RestController
@RequestMapping("/api/v1/events")
@RequiredArgsConstructor
@Tag(name = "Events", description = "Create and manage events; browse and count available tickets")
public class EventController {

    private final EventService eventService;
    private final TicketService ticketService;

    @Operation(summary = "List events",
               description = "Returns all events, or only those matching every filter given. Filters combine " +
                             "(AND): e.g. venueId + performerId + start returns that performer's events at that " +
                             "venue from start onward. start and end are inclusive and each works on its own. " +
                             "Ordered by event date.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Event list (may be empty)"),
            @ApiResponse(responseCode = "400", description = "start is after end, or a malformed parameter", content = @Content)
    })
    @GetMapping
    public ResponseEntity<List<EventResponse>> getAllEvents(
            @Parameter(description = "Filter by venue ID") @RequestParam(required = false) Long venueId,
            @Parameter(description = "Filter by performer ID (events this performer appears in)")
                @RequestParam(required = false) Long performerId,
            @Parameter(description = "Events on or after this time (ISO 8601, e.g. 2025-06-01T00:00:00)")
                @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime start,
            @Parameter(description = "Events on or before this time (ISO 8601, e.g. 2025-06-30T23:59:59)")
                @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime end) {
        log.debug("Received request to list events: venueId={}, performerId={}, start={}, end={}",
                venueId, performerId, start, end);
        EventSearchCriteria criteria = new EventSearchCriteria(venueId, performerId, start, end);
        if (criteria.equals(EventSearchCriteria.none())) {
            // The unfiltered list keeps its own cache entry, shared with the Thymeleaf UI.
            return ResponseEntity.ok(eventService.getAllEvents());
        }
        return ResponseEntity.ok(eventService.searchEvents(criteria));
    }

    @Operation(summary = "Get event by ID")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Event found",
                    content = @Content(schema = @Schema(implementation = EventResponse.class))),
            @ApiResponse(responseCode = "404", description = "Event not found", content = @Content)
    })
    @GetMapping("/{id}")
    public ResponseEntity<EventResponse> getEventById(
            @Parameter(description = "Event ID") @PathVariable Long id) {
        log.debug("Received request to get event id={}", id);
        return ResponseEntity.ok(eventService.getEventById(id));
    }

    @Operation(summary = "List available tickets for an event",
               description = "Returns a paginated page of tickets for the given event that are AVAILABLE in " +
                             "Postgres and not currently held (reserved) in Redis, ordered by ticket id. Each ticket " +
                             "includes the venue and performers derived from the event.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Page of available tickets (may be empty)"),
            @ApiResponse(responseCode = "404", description = "Event not found", content = @Content)
    })
    @GetMapping("/{id}/tickets/available")
    public ResponseEntity<PagedResponse<TicketResponse>> getAvailableTickets(
            @Parameter(description = "Event ID") @PathVariable Long id,
            @Parameter(description = "Page number, 0-based") @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Page size (1-100)") @RequestParam(defaultValue = "20") int size) {
        log.debug("Received request for available tickets of event id={}, page={}, size={}", id, page, size);
        return ResponseEntity.ok(ticketService.getAvailableTickets(id, page, size));
    }

    @Operation(summary = "Reserve the next available ticket for an event",
               security = @SecurityRequirement(name = "bearerAuth"),
               description = "Requires authentication (any role). Picks the lowest-id ticket that is AVAILABLE " +
                             "in Postgres and not already held, and places a Redis hold on it for the caller (from " +
                             "the JWT) that expires on its own after the configured hold TTL — the same end state " +
                             "as POST /api/v1/tickets/{id}/reserve, without choosing a ticket. Postgres is not " +
                             "written; the response shows RESERVED and holdExpiresAt. Concurrent calls reserve " +
                             "different tickets.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Ticket reserved",
                    content = @Content(schema = @Schema(implementation = TicketResponse.class))),
            @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content),
            @ApiResponse(responseCode = "404", description = "Event not found", content = @Content),
            @ApiResponse(responseCode = "409", description = "No unheld AVAILABLE tickets left for this event",
                    content = @Content),
            @ApiResponse(responseCode = "503", description = "Reservation store (Redis) unavailable",
                    content = @Content)
    })
    @PostMapping("/{id}/tickets/reserve")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<TicketResponse> reserveAvailableTicket(
            @Parameter(description = "Event ID") @PathVariable Long id) {
        log.debug("Received request to reserve next available ticket for event id={}", id);
        return ResponseEntity.ok(ticketService.reserveAvailableTicket(id));
    }

    @Operation(summary = "Create event", security = @SecurityRequirement(name = "bearerAuth"),
               description = "Requires ROLE_ADMIN. ticketsTotal must not exceed the venue's capacity and is fixed " +
                             "for the life of the event — it cannot be changed by a later update. " +
                             "Synchronously creates one AVAILABLE ticket per unit of ticketsTotal.")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Event created",
                    content = @Content(schema = @Schema(implementation = EventResponse.class))),
            @ApiResponse(responseCode = "400", description = "Validation error, invalid performer/venue IDs, " +
                    "or ticketsTotal exceeds venue capacity", content = @Content),
            @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content),
            @ApiResponse(responseCode = "403", description = "Requires ROLE_ADMIN", content = @Content)
    })
    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<EventResponse> createEvent(@Valid @RequestBody EventRequest request) {
        log.debug("Received request to create event name='{}'", request.getName());
        return ResponseEntity.status(HttpStatus.CREATED).body(eventService.createEvent(request));
    }

    @Operation(summary = "Update event", security = @SecurityRequirement(name = "bearerAuth"),
               description = "Requires ROLE_ADMIN. Unlike the create payload, this has no ticketsTotal field — " +
                             "it is fixed at creation and cannot be changed, so the update payload doesn't offer " +
                             "a field whose value would be silently ignored.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Event updated",
                    content = @Content(schema = @Schema(implementation = EventResponse.class))),
            @ApiResponse(responseCode = "400", description = "Validation error or invalid venue/performer IDs",
                    content = @Content),
            @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content),
            @ApiResponse(responseCode = "403", description = "Requires ROLE_ADMIN", content = @Content),
            @ApiResponse(responseCode = "404", description = "Event not found", content = @Content)
    })
    @PutMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<EventResponse> updateEvent(
            @Parameter(description = "Event ID") @PathVariable Long id,
            @Valid @RequestBody UpdateEventRequest request) {
        log.debug("Received request to update event id={}", id);
        return ResponseEntity.ok(eventService.updateEvent(id, toEventRequest(request)));
    }

    /**
     * Maps the public {@link UpdateEventRequest} (no {@code ticketsTotal}) to the internal
     * {@link EventRequest} {@code EventService.updateEvent} still accepts. The placeholder
     * {@code ticketsTotal(0)} is never read — {@code EventService.updateEvent} ignores that field
     * unconditionally — and no Bean Validation re-runs on this manually-built object (validation
     * already ran on {@code request} itself via {@code @Valid} above), so the placeholder doesn't
     * need to satisfy {@code EventRequest.ticketsTotal}'s own {@code @Min(0)} for any real reason;
     * {@code 0} is just a tidy, harmless default.
     */
    private EventRequest toEventRequest(UpdateEventRequest request) {
        EventRequest eventRequest = new EventRequest();
        eventRequest.setName(request.getName());
        eventRequest.setDescription(request.getDescription());
        eventRequest.setEventDate(request.getEventDate());
        eventRequest.setTicketPrice(request.getTicketPrice());
        eventRequest.setTicketsTotal(0);
        eventRequest.setVenueId(request.getVenueId());
        eventRequest.setPerformerIds(request.getPerformerIds());
        return eventRequest;
    }

    @Operation(summary = "Get the live count of available tickets for an event",
               description = "Computes the number of tickets available to reserve: AVAILABLE in Postgres minus " +
                             "those currently held in Redis — not a stored counter. Cached in Redis for 5 seconds, " +
                             "so the value may lag " +
                             "up to 5 seconds behind concurrent reserve/release/purchase/cancel calls. Distinct " +
                             "from ticketsTotal, which is the event's fixed total capacity and never changes after " +
                             "creation.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Number of unheld AVAILABLE tickets"),
            @ApiResponse(responseCode = "404", description = "Event not found", content = @Content)
    })
    @GetMapping("/{id}/tickets/available/count")
    public ResponseEntity<Long> getNumAvailableTickets(
            @Parameter(description = "Event ID") @PathVariable Long id) {
        log.debug("Received request for available ticket count of event id={}", id);
        return ResponseEntity.ok(eventService.getNumAvailableTickets(id));
    }

    @Operation(summary = "Delete event", security = @SecurityRequirement(name = "bearerAuth"),
               description = "Requires ROLE_ADMIN.")
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Event deleted", content = @Content),
            @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content),
            @ApiResponse(responseCode = "403", description = "Requires ROLE_ADMIN", content = @Content),
            @ApiResponse(responseCode = "404", description = "Event not found", content = @Content)
    })
    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Void> deleteEvent(
            @Parameter(description = "Event ID") @PathVariable Long id) {
        log.debug("Received request to delete event id={}", id);
        eventService.deleteEvent(id);
        return ResponseEntity.noContent().build();
    }
}
