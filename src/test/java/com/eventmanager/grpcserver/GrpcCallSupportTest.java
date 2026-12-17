package com.eventmanager.grpcserver;

import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;

class GrpcCallSupportTest {

  /** Records the error, if any, an RPC reported. */
  private static final class RecordingObserver implements StreamObserver<Object> {
    Throwable error;

    @Override
    public void onNext(Object value) {}

    @Override
    public void onError(Throwable t) {
      error = t;
    }

    @Override
    public void onCompleted() {}

    Status.Code code() {
      return ((StatusRuntimeException) error).getStatus().getCode();
    }
  }

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  private static SecurityContext securityContext(String role) {
    SecurityContext context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            "alice", null, List.of(new SimpleGrantedAuthority(role))));
    return context;
  }

  /**
   * Runs {@code body} with {@code securityContext} attached to the gRPC Context, as the interceptor
   * does.
   */
  private static void withCaller(SecurityContext securityContext, Runnable body) {
    Context.current().withValue(GrpcCallSupport.SECURITY_CONTEXT_KEY, securityContext).run(body);
  }

  @Test
  void run_copiesTheCallerIntoSecurityContextHolderAndClearsItAfterwards() {
    RecordingObserver observer = new RecordingObserver();
    AtomicReference<Authentication> seen = new AtomicReference<>();

    withCaller(
        securityContext("ROLE_USER"),
        () ->
            GrpcCallSupport.run(
                observer, () -> seen.set(SecurityContextHolder.getContext().getAuthentication())));

    assertThat(seen.get().getName()).isEqualTo("alice");
    assertThat(observer.error).isNull();
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
  }

  @Test
  void run_anonymous_stillRunsTheAction() {
    RecordingObserver observer = new RecordingObserver();
    AtomicBoolean ran = new AtomicBoolean();

    GrpcCallSupport.run(observer, () -> ran.set(true));

    assertThat(ran).isTrue();
    assertThat(observer.error).isNull();
  }

  @Test
  void run_exception_isReportedAsAMappedStatus() {
    RecordingObserver observer = new RecordingObserver();

    GrpcCallSupport.run(
        observer,
        () -> {
          throw new IllegalArgumentException("wrong status");
        });

    assertThat(observer.code()).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
  }

  @Test
  void runAuthenticated_anonymous_isUnauthenticatedAndSkipsTheAction() {
    RecordingObserver observer = new RecordingObserver();
    AtomicBoolean ran = new AtomicBoolean();

    GrpcCallSupport.runAuthenticated(observer, () -> ran.set(true));

    assertThat(observer.code()).isEqualTo(Status.Code.UNAUTHENTICATED);
    assertThat(ran).isFalse();
  }

  @Test
  void runAuthenticated_withCaller_runsTheAction() {
    RecordingObserver observer = new RecordingObserver();
    AtomicBoolean ran = new AtomicBoolean();

    withCaller(
        securityContext("ROLE_USER"),
        () -> GrpcCallSupport.runAuthenticated(observer, () -> ran.set(true)));

    assertThat(ran).isTrue();
    assertThat(observer.error).isNull();
  }

  @Test
  void runAdmin_anonymous_isUnauthenticatedNotPermissionDenied() {
    RecordingObserver observer = new RecordingObserver();

    GrpcCallSupport.runAdmin(observer, () -> {});

    assertThat(observer.code()).isEqualTo(Status.Code.UNAUTHENTICATED);
  }

  @Test
  void runAdmin_userRole_isPermissionDeniedAndSkipsTheAction() {
    RecordingObserver observer = new RecordingObserver();
    AtomicBoolean ran = new AtomicBoolean();

    withCaller(
        securityContext("ROLE_USER"),
        () -> GrpcCallSupport.runAdmin(observer, () -> ran.set(true)));

    assertThat(observer.code()).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(ran).isFalse();
  }

  @Test
  void runAdmin_adminRole_runsTheAction() {
    RecordingObserver observer = new RecordingObserver();
    AtomicBoolean ran = new AtomicBoolean();

    withCaller(
        securityContext("ROLE_ADMIN"),
        () -> GrpcCallSupport.runAdmin(observer, () -> ran.set(true)));

    assertThat(ran).isTrue();
    assertThat(observer.error).isNull();
  }
}
