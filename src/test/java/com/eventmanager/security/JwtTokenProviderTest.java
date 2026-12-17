package com.eventmanager.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.test.util.ReflectionTestUtils;

class JwtTokenProviderTest {

  // Test-only keys (base64 of 32+ bytes), the same one application-test.yml uses and another one.
  private static final String SECRET =
      "dGVzdFNlY3JldEtleUZvclRlc3RpbmdQdXJwb3Nlc09ubHkxMjM0NTY3ODk=";
  private static final String OTHER_SECRET =
      "YW5vdGhlclNlY3JldEtleUZvclRlc3RpbmdPbmx5QWJjZGVmZ2hpams=";

  private JwtTokenProvider provider;

  @BeforeEach
  void setUp() {
    provider = provider(SECRET, 60_000);
  }

  private static JwtTokenProvider provider(String secret, long expirationMs) {
    JwtTokenProvider p = new JwtTokenProvider();
    ReflectionTestUtils.setField(p, "jwtSecret", secret);
    ReflectionTestUtils.setField(p, "jwtExpirationMs", expirationMs);
    return p;
  }

  private static Authentication authFor(String username) {
    User principal = new User(username, "unused", List.of(new SimpleGrantedAuthority("ROLE_USER")));
    return new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
  }

  @Test
  void generateToken_thenGetUsername_roundTripsTheSubject() {
    String token = provider.generateToken(authFor("alice"));

    assertThat(provider.validateToken(token)).isTrue();
    assertThat(provider.getUsernameFromToken(token)).isEqualTo("alice");
  }

  @Test
  void validateToken_expiredToken_isFalse() {
    String token = provider(SECRET, -1_000).generateToken(authFor("alice"));

    assertThat(provider.validateToken(token)).isFalse();
  }

  @Test
  void validateToken_signedWithAnotherKey_isFalse() {
    String token = provider(OTHER_SECRET, 60_000).generateToken(authFor("alice"));

    assertThat(provider.validateToken(token)).isFalse();
  }

  @Test
  void validateToken_tamperedPayload_isFalse() {
    String token = provider.generateToken(authFor("alice"));
    int signatureStart = token.lastIndexOf('.');
    String forged = token.substring(0, signatureStart) + "x" + token.substring(signatureStart);

    assertThat(provider.validateToken(forged)).isFalse();
  }

  @Test
  void validateToken_garbageOrEmpty_isFalse() {
    assertThat(provider.validateToken("not-a-jwt")).isFalse();
    assertThat(provider.validateToken("")).isFalse();
  }
}
