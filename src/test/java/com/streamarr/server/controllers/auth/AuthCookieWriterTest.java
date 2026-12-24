package com.streamarr.server.controllers.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.properties.AuthTokenProperties;
import com.streamarr.server.services.auth.KnownClientToken;
import com.streamarr.server.web.AuthCookiePolicy;
import com.streamarr.server.web.AuthCookies;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.ResponseCookie;

@Tag("UnitTest")
@DisplayName("Auth Cookie Writer Tests")
class AuthCookieWriterTest {

  private static final UUID ACCOUNT_ID = UUID.randomUUID();

  @ParameterizedTest
  @CsvSource({"SECURE, true", "INSECURE_DEVELOPMENT, false"})
  @DisplayName(
      "Should apply the configured Secure attribute to every cookie when cookie security varies")
  void shouldApplyConfiguredSecureAttributeToEveryCookieWhenCookieSecurityVaries(
      AuthCookiePolicy policy, boolean expectedSecure) {
    // Safari refuses to store or send a Secure cookie over http://localhost, so dropping the
    // attribute is the only way a cookie-mode session survives there.
    var cookies = allCookiesFrom(writerWith(policy));

    assertThat(cookies)
        .hasSize(6)
        .allSatisfy(cookie -> assertThat(cookie.isSecure()).isEqualTo(expectedSecure));
  }

  @ParameterizedTest
  @EnumSource(AuthCookiePolicy.class)
  @DisplayName("Should keep httpOnly and SameSite=Strict when cookie security varies")
  void shouldKeepHttpOnlyAndStrictSameSiteWhenCookieSecurityVaries(AuthCookiePolicy policy) {
    // The development relaxation covers Secure and nothing else: ADR 0016 rests on browsers never
    // touching tokens from script, and the service worker design assumes unreadable cookies.
    var cookies = allCookiesFrom(writerWith(policy));

    assertThat(cookies)
        .hasSize(6)
        .allSatisfy(cookie -> {
          assertThat(cookie.isHttpOnly()).isTrue();
          assertThat(cookie.getSameSite()).isEqualTo("Strict");
        });
  }

  @Test
  @DisplayName("Should send the known-client cookie only to login when the token is stored")
  void shouldSendKnownClientCookieOnlyToLoginWhenTokenIsStored() {
    var writer = writerWith(AuthCookiePolicy.SECURE);

    var stored = writer.knownClientCookie(new KnownClientToken(ACCOUNT_ID, "known-client-token"));
    var expired = writer.expiredKnownClientCookie(stored.getName());

    assertThat(stored.getName()).isEqualTo("streamarr_known_client_" + ACCOUNT_ID);
    assertThat(stored.getValue()).isEqualTo("known-client-token");
    assertThat(stored.getPath()).isEqualTo("/api/auth/login").isEqualTo(expired.getPath());
    assertThat(stored.getMaxAge()).isEqualTo(Duration.ofDays(400));
    assertThat(expired.getMaxAge()).isEqualTo(Duration.ZERO);
    assertThat(expired.getValue()).isEmpty();
  }

  private static List<ResponseCookie> allCookiesFrom(AuthCookieWriter writer) {
    return List.of(
        writer.accessCookie("access-token"),
        writer.knownClientCookie(new KnownClientToken(ACCOUNT_ID, "known-client-token")),
        writer.refreshCookie("refresh-token"),
        writer.expiredAccessCookie(),
        writer.expiredRefreshCookie(),
        writer.expiredKnownClientCookie(AuthCookies.knownClientCookie(ACCOUNT_ID)));
  }

  private static AuthCookieWriter writerWith(AuthCookiePolicy policy) {
    return new AuthCookieWriter(
        AuthTokenProperties.builder()
            .accessTokenTtl(Duration.ofMinutes(10))
            .refreshTokenTtl(Duration.ofDays(30))
            .knownClientTokenTtl(Duration.ofDays(400))
            .rotationGrace(Duration.ofSeconds(30))
            .build(),
        policy);
  }
}
