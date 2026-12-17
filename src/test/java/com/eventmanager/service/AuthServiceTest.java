package com.eventmanager.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.eventmanager.dto.AuthResponse;
import com.eventmanager.dto.LoginRequest;
import com.eventmanager.dto.RegisterRequest;
import com.eventmanager.model.Role;
import com.eventmanager.model.User;
import com.eventmanager.repository.UserRepository;
import com.eventmanager.security.JwtTokenProvider;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

  @Mock private AuthenticationManager authenticationManager;
  @Mock private UserRepository userRepository;
  @Mock private PasswordEncoder passwordEncoder;
  @Mock private JwtTokenProvider tokenProvider;
  @InjectMocks private AuthService authService;

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  private static RegisterRequest registerRequest() {
    RegisterRequest request = new RegisterRequest();
    request.setUsername("alice");
    request.setEmail("alice@example.com");
    request.setPassword("password123");
    return request;
  }

  private static LoginRequest loginRequest(String password) {
    LoginRequest request = new LoginRequest();
    request.setUsername("alice");
    request.setPassword(password);
    return request;
  }

  @Test
  void register_newUser_storesEncodedPasswordAsRoleUserAndReturnsToken() {
    Authentication auth = new UsernamePasswordAuthenticationToken("alice", null);
    when(userRepository.existsByUsername("alice")).thenReturn(false);
    when(userRepository.existsByEmail("alice@example.com")).thenReturn(false);
    when(passwordEncoder.encode("password123")).thenReturn("encoded");
    when(authenticationManager.authenticate(any())).thenReturn(auth);
    when(tokenProvider.generateToken(auth)).thenReturn("jwt");

    AuthResponse response = authService.register(registerRequest());

    ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
    verify(userRepository).save(saved.capture());
    assertThat(saved.getValue().getPassword()).isEqualTo("encoded");
    assertThat(saved.getValue().getRole()).isEqualTo(Role.ROLE_USER);
    assertThat(response.getToken()).isEqualTo("jwt");
    assertThat(response.getUsername()).isEqualTo("alice");
    assertThat(response.getEmail()).isEqualTo("alice@example.com");
    assertThat(response.getRole()).isEqualTo("ROLE_USER");
    assertThat(response.toString()).doesNotContain("password123");
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(auth);
  }

  @Test
  void register_usernameTaken_throwsWithoutSaving() {
    when(userRepository.existsByUsername("alice")).thenReturn(true);

    assertThatThrownBy(() -> authService.register(registerRequest()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Username is already taken");
    verify(userRepository, never()).save(any());
    verifyNoInteractions(authenticationManager, tokenProvider);
  }

  @Test
  void register_emailInUse_throwsWithoutSaving() {
    when(userRepository.existsByUsername("alice")).thenReturn(false);
    when(userRepository.existsByEmail("alice@example.com")).thenReturn(true);

    assertThatThrownBy(() -> authService.register(registerRequest()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Email is already in use");
    verify(userRepository, never()).save(any());
  }

  @Test
  void login_validCredentials_returnsTokenAndUserDetails() {
    Authentication auth = new UsernamePasswordAuthenticationToken("alice", null);
    when(authenticationManager.authenticate(any())).thenReturn(auth);
    when(tokenProvider.generateToken(auth)).thenReturn("jwt");
    when(userRepository.findByUsername("alice"))
        .thenReturn(
            Optional.of(
                User.builder()
                    .username("alice")
                    .email("alice@example.com")
                    .password("encoded")
                    .role(Role.ROLE_ADMIN)
                    .build()));

    AuthResponse response = authService.login(loginRequest("password123"));

    assertThat(response.getToken()).isEqualTo("jwt");
    assertThat(response.getRole()).isEqualTo("ROLE_ADMIN");
    assertThat(response.toString()).doesNotContain("password123").doesNotContain("encoded");
  }

  @Test
  void login_badCredentials_propagatesWithoutIssuingToken() {
    when(authenticationManager.authenticate(any()))
        .thenThrow(new BadCredentialsException("Bad credentials"));

    assertThatThrownBy(() -> authService.login(loginRequest("wrong")))
        .isInstanceOf(BadCredentialsException.class);
    verifyNoInteractions(tokenProvider);
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
  }
}
