package com.eventmanager.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.eventmanager.dto.VenueDto;
import com.eventmanager.exception.ResourceNotFoundException;
import com.eventmanager.service.VenueService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class VenueControllerTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;

  @MockBean private VenueService venueService;

  private static VenueDto garden() {
    return VenueDto.builder()
        .id(1L)
        .name("Madison Square Garden")
        .address("4 Pennsylvania Plaza")
        .city("New York")
        .state("NY")
        .zipCode("10001")
        .capacity(20000)
        .build();
  }

  private static VenueDto newVenue() {
    VenueDto dto = garden();
    dto.setId(null);
    return dto;
  }

  private String body(VenueDto dto) throws Exception {
    return objectMapper.writeValueAsString(dto);
  }

  @Test
  void getAllVenues_noCity_listsAllAnonymously() throws Exception {
    when(venueService.getAllVenues()).thenReturn(List.of(garden()));

    mockMvc
        .perform(get("/api/v1/venues"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].name").value("Madison Square Garden"));

    verify(venueService, never()).getVenuesByCity(any());
  }

  @Test
  void getAllVenues_withCity_filtersByCity() throws Exception {
    when(venueService.getVenuesByCity("New York")).thenReturn(List.of(garden()));

    mockMvc
        .perform(get("/api/v1/venues").param("city", "New York"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].city").value("New York"));

    verify(venueService, never()).getAllVenues();
  }

  @Test
  void getVenueById_found_returns200() throws Exception {
    when(venueService.getVenueById(1L)).thenReturn(garden());

    mockMvc
        .perform(get("/api/v1/venues/1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.capacity").value(20000));
  }

  @Test
  void getVenueById_missing_returns404() throws Exception {
    when(venueService.getVenueById(99L))
        .thenThrow(new ResourceNotFoundException("Venue", "id", 99L));

    mockMvc
        .perform(get("/api/v1/venues/99"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.status").value(404));
  }

  @Test
  @WithMockUser(roles = "ADMIN")
  void createVenue_asAdmin_returns201() throws Exception {
    when(venueService.createVenue(any(VenueDto.class))).thenReturn(garden());

    mockMvc
        .perform(
            post("/api/v1/venues")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(newVenue())))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.id").value(1));
  }

  @Test
  @WithMockUser(roles = "ADMIN")
  void createVenue_invalidBody_returns400WithFieldErrors() throws Exception {
    VenueDto invalid = newVenue();
    invalid.setName("");
    invalid.setCapacity(0);

    mockMvc
        .perform(
            post("/api/v1/venues").contentType(MediaType.APPLICATION_JSON).content(body(invalid)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors.name").exists())
        .andExpect(jsonPath("$.errors.capacity").exists());

    verifyNoInteractions(venueService);
  }

  @Test
  @WithMockUser(roles = "USER")
  void createVenue_asUser_returns403() throws Exception {
    mockMvc
        .perform(
            post("/api/v1/venues").contentType(MediaType.APPLICATION_JSON).content(body(garden())))
        .andExpect(status().isForbidden());

    verifyNoInteractions(venueService);
  }

  @Test
  void createVenue_anonymous_returns401() throws Exception {
    mockMvc
        .perform(
            post("/api/v1/venues").contentType(MediaType.APPLICATION_JSON).content(body(garden())))
        .andExpect(status().isUnauthorized());

    verifyNoInteractions(venueService);
  }

  @Test
  @WithMockUser(roles = "ADMIN")
  void updateVenue_asAdmin_returns200() throws Exception {
    when(venueService.updateVenue(eq(1L), any(VenueDto.class))).thenReturn(garden());

    mockMvc
        .perform(
            put("/api/v1/venues/1").contentType(MediaType.APPLICATION_JSON).content(body(garden())))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("Madison Square Garden"));
  }

  @Test
  @WithMockUser(roles = "ADMIN")
  void deleteVenue_asAdmin_returns204() throws Exception {
    mockMvc.perform(delete("/api/v1/venues/1")).andExpect(status().isNoContent());

    verify(venueService).deleteVenue(1L);
  }

  @Test
  @WithMockUser(roles = "ADMIN")
  void deleteVenue_missing_returns404() throws Exception {
    doThrow(new ResourceNotFoundException("Venue", "id", 99L)).when(venueService).deleteVenue(99L);

    mockMvc.perform(delete("/api/v1/venues/99")).andExpect(status().isNotFound());
  }

  @Test
  @WithMockUser(roles = "USER")
  void deleteVenue_asUser_returns403() throws Exception {
    mockMvc.perform(delete("/api/v1/venues/1")).andExpect(status().isForbidden());

    verifyNoInteractions(venueService);
  }
}
