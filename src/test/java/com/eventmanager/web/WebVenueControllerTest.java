package com.eventmanager.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.eventmanager.dto.VenueDto;
import com.eventmanager.service.VenueService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ui.ExtendedModelMap;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.BindingResult;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;

@ExtendWith(MockitoExtension.class)
class WebVenueControllerTest {

  @Mock private VenueService venueService;
  @InjectMocks private WebVenueController controller;

  private static VenueDto venue(Long id) {
    return VenueDto.builder().id(id).name("Garden").city("New York").build();
  }

  private static BindingResult noErrors(VenueDto dto) {
    return new BeanPropertyBindingResult(dto, "venue");
  }

  private static BindingResult withError(VenueDto dto) {
    BindingResult result = new BeanPropertyBindingResult(dto, "venue");
    result.rejectValue("name", "NotBlank", "must not be blank");
    return result;
  }

  @Test
  void list_noCity_showsAllVenues() {
    List<VenueDto> all = List.of(venue(1L));
    when(venueService.getAllVenues()).thenReturn(all);
    ExtendedModelMap model = new ExtendedModelMap();

    assertThat(controller.list(null, model)).isEqualTo("venues/list");
    assertThat(model.get("venues")).isSameAs(all);
    assertThat(model.get("cityFilter")).isNull();
  }

  @Test
  void list_withCity_filtersAndEchoesTheFilter() {
    List<VenueDto> inCity = List.of(venue(1L));
    when(venueService.getVenuesByCity("New York")).thenReturn(inCity);
    ExtendedModelMap model = new ExtendedModelMap();

    controller.list("New York", model);

    assertThat(model.get("venues")).isSameAs(inCity);
    assertThat(model.get("cityFilter")).isEqualTo("New York");
    verify(venueService, never()).getAllVenues();
  }

  @Test
  void view_putsTheVenueInTheModel() {
    VenueDto v = venue(1L);
    when(venueService.getVenueById(1L)).thenReturn(v);
    ExtendedModelMap model = new ExtendedModelMap();

    assertThat(controller.view(1L, model)).isEqualTo("venues/view");
    assertThat(model.get("venue")).isSameAs(v);
  }

  @Test
  void newForm_providesAnEmptyVenue() {
    ExtendedModelMap model = new ExtendedModelMap();

    assertThat(controller.newForm(model)).isEqualTo("venues/form");
    assertThat(model.get("venue")).isInstanceOf(VenueDto.class);
  }

  @Test
  void create_valid_redirectsToTheNewVenueWithAFlashMessage() {
    VenueDto dto = venue(null);
    when(venueService.createVenue(dto)).thenReturn(venue(5L));
    RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();

    assertThat(controller.create(dto, noErrors(dto), redirect)).isEqualTo("redirect:/ui/venues/5");
    assertThat(redirect.getFlashAttributes().get("successMessage"))
        .isEqualTo("Venue created successfully.");
  }

  @Test
  void create_invalid_reRendersTheFormWithoutSaving() {
    VenueDto dto = venue(null);

    assertThat(controller.create(dto, withError(dto), new RedirectAttributesModelMap()))
        .isEqualTo("venues/form");
    verifyNoInteractions(venueService);
  }

  @Test
  void editForm_loadsTheVenue() {
    VenueDto v = venue(1L);
    when(venueService.getVenueById(1L)).thenReturn(v);
    ExtendedModelMap model = new ExtendedModelMap();

    assertThat(controller.editForm(1L, model)).isEqualTo("venues/form");
    assertThat(model.get("venue")).isSameAs(v);
  }

  @Test
  void update_valid_savesAndRedirects() {
    VenueDto dto = venue(1L);
    RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();

    assertThat(controller.update(1L, dto, noErrors(dto), redirect))
        .isEqualTo("redirect:/ui/venues/1");
    verify(venueService).updateVenue(1L, dto);
    assertThat(redirect.getFlashAttributes().get("successMessage"))
        .isEqualTo("Venue updated successfully.");
  }

  @Test
  void update_invalid_reRendersTheFormWithoutSaving() {
    VenueDto dto = venue(1L);

    assertThat(controller.update(1L, dto, withError(dto), new RedirectAttributesModelMap()))
        .isEqualTo("venues/form");
    verifyNoInteractions(venueService);
  }

  @Test
  void delete_deletesAndRedirectsToTheList() {
    RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();

    assertThat(controller.delete(1L, redirect)).isEqualTo("redirect:/ui/venues");
    verify(venueService).deleteVenue(1L);
    assertThat(redirect.getFlashAttributes().get("successMessage")).isEqualTo("Venue deleted.");
  }
}
