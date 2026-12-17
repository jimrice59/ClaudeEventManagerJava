package com.eventmanager.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;

@ExtendWith(MockitoExtension.class)
class JwtAuthenticationFilterTest {

  @Mock private JwtTokenProvider tokenProvider;
  @Mock private UserDetailsServiceImpl userDetailsService;
  @InjectMocks private JwtAuthenticationFilter filter;

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  private MockFilterChain run(MockHttpServletRequest request) throws Exception {
    MockFilterChain chain = new MockFilterChain();
    filter.doFilter(request, new MockHttpServletResponse(), chain);
    return chain;
  }

  @Test
  void doFilter_validBearerToken_authenticatesAndContinues() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.addHeader("Authorization", "Bearer good-token");
    when(tokenProvider.validateToken("good-token")).thenReturn(true);
    when(tokenProvider.getUsernameFromToken("good-token")).thenReturn("alice");
    when(userDetailsService.loadUserByUsername("alice"))
        .thenReturn(new User("alice", "pw", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));

    MockFilterChain chain = run(request);

    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    assertThat(auth).isNotNull();
    assertThat(auth.getName()).isEqualTo("alice");
    assertThat(auth.getAuthorities()).extracting("authority").containsExactly("ROLE_ADMIN");
    assertThat(chain.getRequest()).isSameAs(request);
  }

  @Test
  void doFilter_noAuthorizationHeader_leavesContextEmptyAndContinues() throws Exception {
    MockFilterChain chain = run(new MockHttpServletRequest());

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    assertThat(chain.getRequest()).isNotNull();
    verifyNoInteractions(tokenProvider, userDetailsService);
  }

  @Test
  void doFilter_nonBearerHeader_isIgnored() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.addHeader("Authorization", "Basic dXNlcjpwYXNz");

    MockFilterChain chain = run(request);

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    assertThat(chain.getRequest()).isNotNull();
    verifyNoInteractions(tokenProvider, userDetailsService);
  }

  @Test
  void doFilter_invalidToken_leavesContextEmptyAndContinues() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.addHeader("Authorization", "Bearer bad-token");
    when(tokenProvider.validateToken("bad-token")).thenReturn(false);

    MockFilterChain chain = run(request);

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    assertThat(chain.getRequest()).isNotNull();
    verify(userDetailsService, never()).loadUserByUsername(anyString());
  }
}
