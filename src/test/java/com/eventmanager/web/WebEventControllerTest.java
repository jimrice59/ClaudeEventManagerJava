package com.eventmanager.web;

import com.eventmanager.dto.EventResponse;
import com.eventmanager.dto.PagedResponse;
import com.eventmanager.exception.ReservationsUnavailableException;
import com.eventmanager.service.EventService;
import com.eventmanager.service.PerformerService;
import com.eventmanager.service.TicketService;
import com.eventmanager.service.VenueService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.ui.ExtendedModelMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the Thymeleaf event detail page's handling of a hold-store (Redis) outage: the
 * event still renders, with a banner, instead of GlobalExceptionHandler's JSON 503.
 */
@ExtendWith(MockitoExtension.class)
class WebEventControllerTest {

    @Mock private EventService eventService;
    @Mock private VenueService venueService;
    @Mock private PerformerService performerService;
    @Mock private TicketService ticketService;

    private WebEventController controller;

    @BeforeEach
    void setUp() {
        controller = new WebEventController(eventService, venueService, performerService, ticketService);
    }

    @Test
    void view_rendersEventWithErrorWhenRedisUnavailable() {
        EventResponse event = EventResponse.builder().id(7L).name("Show").build();
        when(eventService.getEventById(7L)).thenReturn(event);
        when(eventService.getNumAvailableTickets(7L))
                .thenThrow(new ReservationsUnavailableException(new QueryTimeoutException("Redis command timed out")));
        ExtendedModelMap model = new ExtendedModelMap();

        String view = controller.view(7L, 0, 10, model);

        assertThat(view).isEqualTo("events/view");
        assertThat(model.get("event")).isSameAs(event);
        assertThat(model.get("errorMessage")).isEqualTo(WebTicketController.RESERVATIONS_UNAVAILABLE_MESSAGE);
        assertThat(model.get("ticketsUnavailable")).isEqualTo(true);
        assertThat(((PagedResponse<?>) model.get("availableTickets")).getContent()).isEmpty();
    }
}
