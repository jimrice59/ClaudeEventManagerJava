package com.eventmanager.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.eventmanager.model.Role;
import com.eventmanager.model.User;
import com.eventmanager.repository.UserRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

@ExtendWith(MockitoExtension.class)
class UserDetailsServiceImplTest {

  @Mock private UserRepository userRepository;
  @InjectMocks private UserDetailsServiceImpl service;

  @Test
  void loadUserByUsername_found_mapsUsernamePasswordAndRole() {
    User user =
        User.builder()
            .id(7L)
            .username("admin")
            .email("admin@example.com")
            .password("{bcrypt}hash")
            .role(Role.ROLE_ADMIN)
            .build();
    when(userRepository.findByUsername("admin")).thenReturn(Optional.of(user));

    UserDetails details = service.loadUserByUsername("admin");

    assertThat(details.getUsername()).isEqualTo("admin");
    assertThat(details.getPassword()).isEqualTo("{bcrypt}hash");
    assertThat(details.getAuthorities()).extracting("authority").containsExactly("ROLE_ADMIN");
  }

  @Test
  void loadUserByUsername_missing_throwsUsernameNotFound() {
    when(userRepository.findByUsername("ghost")).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.loadUserByUsername("ghost"))
        .isInstanceOf(UsernameNotFoundException.class)
        .hasMessageContaining("ghost");
  }
}
