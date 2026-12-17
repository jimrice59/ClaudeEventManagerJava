package com.eventmanager.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.eventmanager.dto.AuthResponse;
import com.eventmanager.dto.LoginRequest;
import com.eventmanager.dto.RegisterRequest;
import com.eventmanager.service.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthControllerTest {

  private static final String REGISTER_BODY =
      "{\"username\":\"alice\",\"email\":\"alice@example.com\",\"password\":\"password123\"}";
  private static final String LOGIN_BODY = "{\"username\":\"alice\",\"password\":\"password123\"}";

  @Autowired private MockMvc mockMvc;

  @MockBean private AuthService authService;

  private static AuthResponse response() {
    return AuthResponse.builder()
        .token("jwt")
        .username("alice")
        .email("alice@example.com")
        .role("ROLE_USER")
        .build();
  }

  @Test
  void register_anonymousWithValidBody_returns200WithToken() throws Exception {
    when(authService.register(any(RegisterRequest.class))).thenReturn(response());

    mockMvc
        .perform(
            post("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content(REGISTER_BODY))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.token").value("jwt"))
        .andExpect(jsonPath("$.role").value("ROLE_USER"));
  }

  @Test
  void register_invalidBody_returns400WithoutCallingService() throws Exception {
    mockMvc
        .perform(
            post("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"al\",\"email\":\"not-an-email\",\"password\":\"short\"}"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(authService);
  }

  @Test
  void register_usernameTaken_returns400() throws Exception {
    when(authService.register(any(RegisterRequest.class)))
        .thenThrow(new IllegalArgumentException("Username is already taken: alice"));

    mockMvc
        .perform(
            post("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content(REGISTER_BODY))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("Username is already taken: alice"));
  }

  @Test
  void login_anonymousWithValidCredentials_returns200WithToken() throws Exception {
    when(authService.login(any(LoginRequest.class))).thenReturn(response());

    mockMvc
        .perform(
            post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).content(LOGIN_BODY))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.token").value("jwt"));
  }

  @Test
  void login_badCredentials_returns401() throws Exception {
    when(authService.login(any(LoginRequest.class)))
        .thenThrow(new BadCredentialsException("Bad credentials"));

    mockMvc
        .perform(
            post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).content(LOGIN_BODY))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void login_blankFields_returns400() throws Exception {
    mockMvc
        .perform(
            post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"\",\"password\":\"\"}"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(authService);
  }
}
