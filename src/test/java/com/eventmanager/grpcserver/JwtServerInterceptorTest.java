package com.eventmanager.grpcserver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.eventmanager.security.JwtTokenProvider;
import com.eventmanager.security.UserDetailsServiceImpl;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.userdetails.User;

@ExtendWith(MockitoExtension.class)
class JwtServerInterceptorTest {

  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

  @Mock private JwtTokenProvider tokenProvider;
  @Mock private UserDetailsServiceImpl userDetailsService;
  @Mock private ServerCall<Object, Object> call;

  private JwtServerInterceptor interceptor;

  /** Whether the next handler was reached, and the security context visible while it ran. */
  private final AtomicBoolean reachedNext = new AtomicBoolean();

  private final AtomicReference<SecurityContext> seenContext = new AtomicReference<>();

  private final ServerCallHandler<Object, Object> next =
      (serverCall, headers) -> {
        reachedNext.set(true);
        seenContext.set(GrpcCallSupport.SECURITY_CONTEXT_KEY.get());
        return new ServerCall.Listener<>() {};
      };

  @BeforeEach
  void setUp() {
    interceptor = new JwtServerInterceptor(tokenProvider, userDetailsService);
  }

  private static Metadata headers(String authorization) {
    Metadata headers = new Metadata();
    if (authorization != null) {
      headers.put(AUTHORIZATION, authorization);
    }
    return headers;
  }

  @Test
  void interceptCall_validToken_attachesTheCallerToTheContext() {
    when(tokenProvider.validateToken("good")).thenReturn(true);
    when(tokenProvider.getUsernameFromToken("good")).thenReturn("alice");
    when(userDetailsService.loadUserByUsername("alice"))
        .thenReturn(new User("alice", "pw", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));

    interceptor.interceptCall(call, headers("Bearer good"), next);

    assertThat(reachedNext).isTrue();
    assertThat(seenContext.get().getAuthentication().getName()).isEqualTo("alice");
    assertThat(seenContext.get().getAuthentication().getAuthorities())
        .extracting("authority")
        .containsExactly("ROLE_ADMIN");
    verify(call, never()).close(any(), any());
  }

  @Test
  void interceptCall_noToken_passesThroughAnonymously() {
    interceptor.interceptCall(call, headers(null), next);

    assertThat(reachedNext).isTrue();
    assertThat(seenContext.get()).isNull();
    verifyNoInteractions(tokenProvider, userDetailsService);
  }

  @Test
  void interceptCall_nonBearerHeader_isTreatedAsNoToken() {
    interceptor.interceptCall(call, headers("Basic dXNlcjpwYXNz"), next);

    assertThat(reachedNext).isTrue();
    assertThat(seenContext.get()).isNull();
    verifyNoInteractions(tokenProvider);
  }

  @Test
  void interceptCall_invalidToken_closesWithUnauthenticated() {
    when(tokenProvider.validateToken("bad")).thenReturn(false);

    interceptor.interceptCall(call, headers("Bearer bad"), next);

    ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
    verify(call).close(status.capture(), any(Metadata.class));
    assertThat(status.getValue().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
    assertThat(reachedNext).isFalse();
    verifyNoInteractions(userDetailsService);
  }
}
