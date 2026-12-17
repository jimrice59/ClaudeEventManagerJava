package com.eventmanager.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@ExtendWith(MockitoExtension.class)
class RateLimitFilterTest {

  @Mock private RateLimiter rateLimiter;

  private RateLimitProperties properties;
  private RateLimitFilter filter;
  private MockHttpServletResponse response;
  private MockFilterChain chain;

  @BeforeEach
  void setUp() {
    properties = new RateLimitProperties();
    properties.setWindowDuration(Duration.ofSeconds(3));
    filter = new RateLimitFilter(rateLimiter, properties);
    response = new MockHttpServletResponse();
    chain = new MockFilterChain();
  }

  private static MockHttpServletRequest request(String uri) {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
    request.setRemoteAddr("10.0.0.5");
    return request;
  }

  @Test
  void doFilter_allowed_passesThrough() throws Exception {
    when(rateLimiter.isAllowed("ip:10.0.0.5")).thenReturn(true);

    filter.doFilter(request("/api/v1/events"), response, chain);

    assertThat(chain.getRequest()).isNotNull();
    assertThat(response.getStatus()).isEqualTo(200);
  }

  @Test
  void doFilter_denied_returns429WithRetryAfterAndStopsTheChain() throws Exception {
    when(rateLimiter.isAllowed("ip:10.0.0.5")).thenReturn(false);

    filter.doFilter(request("/api/v1/events"), response, chain);

    assertThat(chain.getRequest()).isNull();
    assertThat(response.getStatus()).isEqualTo(429);
    assertThat(response.getHeader("Retry-After")).isEqualTo("3");
    assertThat(response.getContentType()).startsWith("application/json");
    assertThat(response.getContentAsString()).contains("\"status\":429");
  }

  @Test
  void doFilter_forwardedFor_usesTheFirstAddressTrimmed() throws Exception {
    MockHttpServletRequest request = request("/ui/events");
    request.addHeader("X-Forwarded-For", " 203.0.113.7 , 10.0.0.1");
    when(rateLimiter.isAllowed("ip:203.0.113.7")).thenReturn(true);

    filter.doFilter(request, response, chain);

    verify(rateLimiter).isAllowed("ip:203.0.113.7");
  }

  @Test
  void doFilter_singleForwardedFor_usesIt() throws Exception {
    MockHttpServletRequest request = request("/ui/events");
    request.addHeader("X-Forwarded-For", "203.0.113.7");
    when(rateLimiter.isAllowed("ip:203.0.113.7")).thenReturn(true);

    filter.doFilter(request, response, chain);

    verify(rateLimiter).isAllowed("ip:203.0.113.7");
  }

  @Test
  void doFilter_actuatorPath_isNeverLimited() throws Exception {
    filter.doFilter(request("/actuator/prometheus"), response, chain);

    assertThat(chain.getRequest()).isNotNull();
    verifyNoInteractions(rateLimiter);
  }

  @Test
  void doFilter_disabled_bypassesTheLimiter() throws Exception {
    properties.setEnabled(false);

    filter.doFilter(request("/api/v1/events"), response, chain);

    assertThat(chain.getRequest()).isNotNull();
    verifyNoInteractions(rateLimiter);
  }
}
