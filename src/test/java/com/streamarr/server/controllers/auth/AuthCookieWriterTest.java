package com.streamarr.server.controllers.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.properties.AuthTokenProperties;
import com.streamarr.server.web.AuthCookiePolicy;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.ResponseCookie;

@Tag("UnitTest")
@DisplayName("Auth Cookie Writer Tests")
class AuthCookieWriterTest {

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
        .hasSize(5)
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
        .hasSize(5)
        .allSatisfy(cookie -> {
          assertThat(cookie.isHttpOnly()).isTrue();
          assertThat(cookie.getSameSite()).isEqualTo("Strict");
        });
  }

  private static List<ResponseCookie> allCookiesFrom(AuthCookieWriter writer) {
    return List.of(
        writer.accessCookie("access-token"),
        writer.loginProofCookie("proof", Duration.ofMinutes(5)),
        writer.refreshCookie("refresh-token"),
        writer.expiredAccessCookie(),
        writer.expiredRefreshCookie());
  }

  private static AuthCookieWriter writerWith(AuthCookiePolicy policy) {
    return new AuthCookieWriter(
        AuthTokenProperties.builder()
            .accessTokenTtl(Duration.ofMinutes(10))
            .refreshTokenTtl(Duration.ofDays(30))
            .rotationGrace(Duration.ofSeconds(30))
            .build(),
        policy);
  }
}
