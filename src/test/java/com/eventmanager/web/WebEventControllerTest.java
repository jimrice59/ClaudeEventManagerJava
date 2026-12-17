package com.eventmanager.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.eventmanager.dto.EventRequest;
import com.eventmanager.dto.EventResponse;
import com.eventmanager.dto.PagedResponse;
import com.eventmanager.dto.PerformerDto;
import com.eventmanager.dto.TicketResponse;
import com.eventmanager.dto.VenueDto;
import com.eventmanager.exception.ReservationsUnavailableException;
import com.eventmanager.service.EventService;
import com.eventmanager.service.PerformerService;
import com.eventmanager.service.TicketService;
import com.eventmanager.service.VenueService;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.MutablePropertyValues;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.ui.ExtendedModelMap;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;

/**
 * Unit tests for the Thymeleaf event pages, including the detail page's handling of a hold-store
 * (Redis) outage: the event still renders, with a banner, instead of GlobalExceptionHandler's JSON
 * 503.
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
    controller =
        new WebEventController(eventService, venueService, performerService, ticketService);
  }

  @Test
  void view_rendersEventWithErrorWhenRedisUnavailable() {
    EventResponse event = EventResponse.builder().id(7L).name("Show").build();
    when(eventService.getEventById(7L)).thenReturn(event);
    when(eventService.getNumAvailableTickets(7L))
        .thenThrow(
            new ReservationsUnavailableException(
                new QueryTimeoutException("Redis command timed out")));
    ExtendedModelMap model = new ExtendedModelMap();

    String view = controller.view(7L, 0, 10, model);

    assertThat(view).isEqualTo("events/view");
    assertThat(model.get("event")).isSameAs(event);
    assertThat(model.get("errorMessage"))
        .isEqualTo(WebTicketController.RESERVATIONS_UNAVAILABLE_MESSAGE);
    assertThat(model.get("ticketsUnavailable")).isEqualTo(true);
    assertThat(((PagedResponse<?>) model.get("availableTickets")).getContent()).isEmpty();
  }

  private static BindingResult noErrors(EventRequest request) {
    return new BeanPropertyBindingResult(request, "event");
  }

  private static BindingResult withError(EventRequest request) {
    BindingResult result = new BeanPropertyBindingResult(request, "event");
    result.rejectValue("name", "NotBlank", "must not be blank");
    return result;
  }

  @Test
  void list_putsAllEventsInTheModel() {
    List<EventResponse> events = List.of(EventResponse.builder().id(1L).build());
    when(eventService.getAllEvents()).thenReturn(events);
    ExtendedModelMap model = new ExtendedModelMap();

    assertThat(controller.list(model)).isEqualTo("events/list");
    assertThat(model.get("events")).isSameAs(events);
  }

  @Test
  void view_showsTheEventWithItsAvailableTickets() {
    EventResponse event = EventResponse.builder().id(7L).name("Show").build();
    PagedResponse<TicketResponse> page =
        PagedResponse.<TicketResponse>builder().content(List.of()).page(1).size(5).build();
    when(eventService.getEventById(7L)).thenReturn(event);
    when(eventService.getNumAvailableTickets(7L)).thenReturn(42L);
    when(ticketService.getAvailableTickets(7L, 1, 5)).thenReturn(page);
    ExtendedModelMap model = new ExtendedModelMap();

    assertThat(controller.view(7L, 1, 5, model)).isEqualTo("events/view");
    assertThat(model.get("numAvailableTickets")).isEqualTo(42L);
    assertThat(model.get("availableTickets")).isSameAs(page);
    assertThat(model.get("ticketsUnavailable")).isNull();
  }

  @Test
  void newForm_providesAnEmptyRequestAndTheFormLists() {
    List<VenueDto> venues = List.of(VenueDto.builder().id(1L).build());
    List<PerformerDto> performers = List.of(PerformerDto.builder().id(2L).build());
    when(venueService.getAllVenues()).thenReturn(venues);
    when(performerService.getAllPerformers()).thenReturn(performers);
    ExtendedModelMap model = new ExtendedModelMap();

    assertThat(controller.newForm(model)).isEqualTo("events/form");
    assertThat(model.get("event")).isInstanceOf(EventRequest.class);
    assertThat(model.get("venues")).isSameAs(venues);
    assertThat(model.get("allPerformers")).isSameAs(performers);
  }

  @Test
  void create_valid_defaultsPerformerIdsAndRedirectsToTheNewEvent() {
    EventRequest request = new EventRequest();
    request.setName("Show");
    when(eventService.createEvent(request)).thenReturn(EventResponse.builder().id(9L).build());
    RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();

    String view = controller.create(request, noErrors(request), new ExtendedModelMap(), redirect);

    assertThat(view).isEqualTo("redirect:/ui/events/9");
    assertThat(request.getPerformerIds()).isEmpty();
    assertThat(redirect.getFlashAttributes().get("successMessage"))
        .isEqualTo("Event created successfully.");
  }

  @Test
  void create_invalid_reRendersTheFormWithItsListsWithoutSaving() {
    EventRequest request = new EventRequest();
    ExtendedModelMap model = new ExtendedModelMap();

    String view =
        controller.create(request, withError(request), model, new RedirectAttributesModelMap());

    assertThat(view).isEqualTo("events/form");
    assertThat(model).containsKeys("venues", "allPerformers");
    verify(eventService, never()).createEvent(request);
  }

  @Test
  void editForm_mapsTheEventBackToAnEditableRequest() {
    EventResponse event =
        EventResponse.builder()
            .id(7L)
            .name("Show")
            .description("Desc")
            .eventDate(LocalDateTime.of(2026, 6, 1, 19, 0))
            .ticketPrice(new BigDecimal("50.00"))
            .ticketsTotal(100)
            .venue(VenueDto.builder().id(3L).build())
            .performers(Set.of(PerformerDto.builder().id(4L).build()))
            .build();
    when(eventService.getEventById(7L)).thenReturn(event);
    ExtendedModelMap model = new ExtendedModelMap();

    assertThat(controller.editForm(7L, model)).isEqualTo("events/form");
    EventRequest request = (EventRequest) model.get("event");
    assertThat(request.getName()).isEqualTo("Show");
    assertThat(request.getEventDate()).isEqualTo(LocalDateTime.of(2026, 6, 1, 19, 0));
    assertThat(request.getTicketPrice()).isEqualByComparingTo("50.00");
    assertThat(request.getTicketsTotal()).isEqualTo(100);
    assertThat(request.getVenueId()).isEqualTo(3L);
    assertThat(request.getPerformerIds()).containsExactly(4L);
    assertThat(model.get("eventId")).isEqualTo(7L);
  }

  @Test
  void update_valid_savesAndRedirects() {
    EventRequest request = new EventRequest();
    RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();

    String view =
        controller.update(7L, request, noErrors(request), new ExtendedModelMap(), redirect);

    assertThat(view).isEqualTo("redirect:/ui/events/7");
    verify(eventService).updateEvent(7L, request);
    assertThat(request.getPerformerIds()).isEmpty();
  }

  @Test
  void update_invalid_reRendersTheFormKeepingTheEventId() {
    EventRequest request = new EventRequest();
    ExtendedModelMap model = new ExtendedModelMap();

    String view =
        controller.update(7L, request, withError(request), model, new RedirectAttributesModelMap());

    assertThat(view).isEqualTo("events/form");
    assertThat(model.get("eventId")).isEqualTo(7L);
    verify(eventService, never()).updateEvent(7L, request);
  }

  @Test
  void delete_deletesAndRedirectsToTheList() {
    RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();

    assertThat(controller.delete(7L, redirect)).isEqualTo("redirect:/ui/events");
    verify(eventService).deleteEvent(7L);
  }

  @Test
  void initBinder_parsesTheDatetimeLocalFormatAndBlanksOutBadInput() {
    EventRequest target = new EventRequest();
    WebDataBinder binder = new WebDataBinder(target, "event");
    controller.initBinder(binder);

    binder.bind(new MutablePropertyValues(java.util.Map.of("eventDate", "2026-06-01T19:30")));
    assertThat(target.getEventDate()).isEqualTo(LocalDateTime.of(2026, 6, 1, 19, 30));

    binder.bind(new MutablePropertyValues(java.util.Map.of("eventDate", "June 1st")));
    assertThat(target.getEventDate()).isNull();
  }
}
