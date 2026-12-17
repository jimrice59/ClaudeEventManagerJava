package com.eventmanager.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.eventmanager.dto.PerformerDto;
import com.eventmanager.service.PerformerService;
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
class WebPerformerControllerTest {

  private static final String URL = "https://example.com/video.mp4";

  @Mock private PerformerService performerService;
  @InjectMocks private WebPerformerController controller;

  private static PerformerDto performer(Long id) {
    return PerformerDto.builder().id(id).name("Radiohead").genre("Alternative").build();
  }

  private static BindingResult withError(PerformerDto dto) {
    BindingResult result = new BeanPropertyBindingResult(dto, "performer");
    result.rejectValue("name", "NotBlank", "must not be blank");
    return result;
  }

  @Test
  void list_noFilter_showsAll() {
    List<PerformerDto> all = List.of(performer(1L));
    when(performerService.getAllPerformers()).thenReturn(all);
    ExtendedModelMap model = new ExtendedModelMap();

    assertThat(controller.list(null, null, model)).isEqualTo("performers/list");
    assertThat(model.get("performers")).isSameAs(all);
  }

  @Test
  void list_nameAndGenre_nameWins() {
    List<PerformerDto> byName = List.of(performer(1L));
    when(performerService.searchPerformers("radio")).thenReturn(byName);
    ExtendedModelMap model = new ExtendedModelMap();

    controller.list("radio", "Rock", model);

    assertThat(model.get("performers")).isSameAs(byName);
    assertThat(model.get("nameFilter")).isEqualTo("radio");
    assertThat(model.get("genreFilter")).isEqualTo("Rock");
    verify(performerService, never()).getPerformersByGenre("Rock");
  }

  @Test
  void list_genreOnly_filtersByGenre() {
    List<PerformerDto> byGenre = List.of(performer(1L));
    when(performerService.getPerformersByGenre("Alternative")).thenReturn(byGenre);
    ExtendedModelMap model = new ExtendedModelMap();

    controller.list(null, "Alternative", model);

    assertThat(model.get("performers")).isSameAs(byGenre);
  }

  @Test
  void view_putsThePerformerInTheModel() {
    PerformerDto p = performer(1L);
    when(performerService.getPerformerById(1L)).thenReturn(p);
    ExtendedModelMap model = new ExtendedModelMap();

    assertThat(controller.view(1L, model)).isEqualTo("performers/view");
    assertThat(model.get("performer")).isSameAs(p);
  }

  @Test
  void create_valid_redirectsToTheNewPerformer() {
    PerformerDto dto = performer(null);
    when(performerService.createPerformer(dto)).thenReturn(performer(3L));
    RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();

    assertThat(controller.create(dto, new BeanPropertyBindingResult(dto, "performer"), redirect))
        .isEqualTo("redirect:/ui/performers/3");
    assertThat(redirect.getFlashAttributes().get("successMessage"))
        .isEqualTo("Performer created successfully.");
  }

  @Test
  void create_invalid_reRendersTheForm() {
    PerformerDto dto = performer(null);

    assertThat(controller.create(dto, withError(dto), new RedirectAttributesModelMap()))
        .isEqualTo("performers/form");
    verifyNoInteractions(performerService);
  }

  @Test
  void update_invalid_reRendersTheForm() {
    PerformerDto dto = performer(1L);

    assertThat(controller.update(1L, dto, withError(dto), new RedirectAttributesModelMap()))
        .isEqualTo("performers/form");
    verifyNoInteractions(performerService);
  }

  @Test
  void update_valid_savesAndRedirects() {
    PerformerDto dto = performer(1L);

    assertThat(
            controller.update(
                1L,
                dto,
                new BeanPropertyBindingResult(dto, "performer"),
                new RedirectAttributesModelMap()))
        .isEqualTo("redirect:/ui/performers/1");
    verify(performerService).updatePerformer(1L, dto);
  }

  @Test
  void addVideo_addsAndRedirectsToThePerformer() {
    RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();

    assertThat(controller.addVideo(1L, URL, redirect)).isEqualTo("redirect:/ui/performers/1");
    verify(performerService).addVideo(1L, URL);
    assertThat(redirect.getFlashAttributes().get("successMessage")).isEqualTo("Video added.");
  }

  @Test
  void deleteVideo_removesAndRedirectsToThePerformer() {
    RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();

    assertThat(controller.deleteVideo(1L, URL, redirect)).isEqualTo("redirect:/ui/performers/1");
    verify(performerService).deleteVideo(1L, URL);
    assertThat(redirect.getFlashAttributes().get("successMessage")).isEqualTo("Video removed.");
  }

  @Test
  void delete_deletesAndRedirectsToTheList() {
    RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();

    assertThat(controller.delete(1L, redirect)).isEqualTo("redirect:/ui/performers");
    verify(performerService).deletePerformer(1L);
  }
}
