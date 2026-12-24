package com.streamarr.server.controllers.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.properties.AuthTokenProperties;
import com.streamarr.server.services.auth.AccessToken;
import com.streamarr.server.services.auth.KnownClientToken;
import com.streamarr.server.services.auth.TokenScope;
import com.streamarr.server.web.AuthCookiePolicy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

@Tag("UnitTest")
@DisplayName("Auth Token Response Writer Tests")
class AuthTokenResponseWriterTest {

  private static final Instant EXPIRES_AT = Instant.parse("2026-08-26T16:00:00Z");
  private static final UUID ACCOUNT_ID = UUID.randomUUID();
  private static final AccessToken ACCESS_TOKEN =
      AccessToken.builder()
          .value("access-token")
          .expiresAt(EXPIRES_AT)
          .scope(TokenScope.ACCOUNT)
          .build();
  private final AuthTokenResponseWriter writer = new AuthTokenResponseWriter(cookieWriter());

  @Test
  @DisplayName("Should return both credentials in the body when token delivery is requested")
  void shouldReturnBothCredentialsInBodyWhenTokenDeliveryIsRequested() {
    var response =
        writer.withRefreshToken(
            AuthTokenResponseWriter.RefreshResponse.builder()
                .status(HttpStatus.CREATED)
                .accessToken(ACCESS_TOKEN)
                .rawRefreshToken("refresh-token")
                .cookieMode(false)
                .build());

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE)).isNull();
    assertThat(response.getBody())
        .extracting(
            AuthTokensResponse::accessToken,
            AuthTokensResponse::accessTokenExpiresAt,
            AuthTokensResponse::scope,
            AuthTokensResponse::refreshToken)
        .containsExactly(
            "access-token", EXPIRES_AT, TokenScope.ACCOUNT.claimValue(), "refresh-token");
  }

  @Test
  @DisplayName("Should return both credentials as cookies when cookie delivery is requested")
  void shouldReturnBothCredentialsAsCookiesWhenCookieDeliveryIsRequested() {
    var response =
        writer.withRefreshToken(
            AuthTokenResponseWriter.RefreshResponse.builder()
                .status(HttpStatus.CREATED)
                .accessToken(ACCESS_TOKEN)
                .rawRefreshToken("refresh-token")
                .cookieMode(true)
                .build());

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE))
        .hasSize(2)
        .anySatisfy(cookie -> assertThat(cookie).startsWith("streamarr_access=access-token"))
        .anySatisfy(cookie -> assertThat(cookie).startsWith("streamarr_refresh=refresh-token"));
    assertThat(response.getBody())
        .extracting(
            AuthTokensResponse::accessToken,
            AuthTokensResponse::accessTokenExpiresAt,
            AuthTokensResponse::scope,
            AuthTokensResponse::refreshToken)
        .containsExactly(null, EXPIRES_AT, TokenScope.ACCOUNT.claimValue(), null);
  }

  @Test
  @DisplayName("Should return the known-client token in the body when token delivery is requested")
  void shouldReturnKnownClientTokenInBodyWhenTokenDeliveryIsRequested() {
    var response = writer.withRefreshToken(knownClientResponse().cookieMode(false).build());

    assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE)).isNull();
    assertThat(response.getBody().knownClientToken()).isEqualTo("known-client-token");
  }

  @Test
  @DisplayName(
      "Should store the known-client token and expire the others when cookie delivery is requested")
  void shouldStoreKnownClientTokenAndExpireOthersWhenCookieDeliveryIsRequested() {
    var response = writer.withRefreshToken(knownClientResponse().cookieMode(true).build());

    assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE))
        .hasSize(4)
        .anySatisfy(cookie ->
            assertThat(cookie)
                .startsWith("streamarr_known_client_" + ACCOUNT_ID + "=known-client-token"))
        .anySatisfy(cookie ->
            assertThat(cookie).startsWith("streamarr_known_client_old=; ").contains("Max-Age=0"));
    assertThat(response.getBody().knownClientToken()).isNull();
  }

  private static AuthTokenResponseWriter.RefreshResponse.RefreshResponseBuilder
      knownClientResponse() {
    return AuthTokenResponseWriter.RefreshResponse.builder()
        .status(HttpStatus.OK)
        .accessToken(ACCESS_TOKEN)
        .rawRefreshToken("refresh-token")
        .knownClientToken(new KnownClientToken(ACCOUNT_ID, "known-client-token"))
        .expiredCookies(
            List.of(cookieWriter().expiredKnownClientCookie("streamarr_known_client_old")));
  }

  @Test
  @DisplayName(
      "Should return only the access credential in the body when token delivery is requested")
  void shouldReturnOnlyAccessCredentialInBodyWhenTokenDeliveryIsRequested() {
    var response = writer.accessOnly(ACCESS_TOKEN, false);

    assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE)).isNull();
    assertThat(response.getBody())
        .extracting(
            AuthTokensResponse::accessToken,
            AuthTokensResponse::accessTokenExpiresAt,
            AuthTokensResponse::scope,
            AuthTokensResponse::refreshToken)
        .containsExactly("access-token", EXPIRES_AT, TokenScope.ACCOUNT.claimValue(), null);
  }

  @Test
  @DisplayName(
      "Should return only the access credential as a cookie when cookie delivery is requested")
  void shouldReturnOnlyAccessCredentialAsCookieWhenCookieDeliveryIsRequested() {
    var response = writer.accessOnly(ACCESS_TOKEN, true);

    assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE))
        .singleElement()
        .asString()
        .startsWith("streamarr_access=access-token");
    assertThat(response.getBody())
        .extracting(
            AuthTokensResponse::accessToken,
            AuthTokensResponse::accessTokenExpiresAt,
            AuthTokensResponse::scope,
            AuthTokensResponse::refreshToken)
        .containsExactly(null, EXPIRES_AT, TokenScope.ACCOUNT.claimValue(), null);
  }

  private static AuthCookieWriter cookieWriter() {
    return new AuthCookieWriter(
        AuthTokenProperties.builder()
            .accessTokenTtl(Duration.ofMinutes(10))
            .refreshTokenTtl(Duration.ofDays(30))
            .rotationGrace(Duration.ofSeconds(30))
            .build(),
        AuthCookiePolicy.SECURE);
  }
}
