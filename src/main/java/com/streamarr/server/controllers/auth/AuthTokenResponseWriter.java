package com.streamarr.server.controllers.auth;

import com.streamarr.server.services.auth.AccessToken;
import com.streamarr.server.services.auth.KnownClientToken;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class AuthTokenResponseWriter {

  private final AuthCookieWriter cookieWriter;

  public ResponseEntity<AuthTokensResponse> withRefreshToken(RefreshResponse response) {
    var body = bodyOf(response.accessToken()).recoveryCode(response.recoveryCode());
    if (!response.cookieMode()) {
      return ResponseEntity.status(response.status())
          .body(
              body.accessToken(response.accessToken().value())
                  .refreshToken(response.rawRefreshToken())
                  .knownClientToken(
                      Optional.ofNullable(response.knownClientToken())
                          .map(KnownClientToken::value)
                          .orElse(null))
                  .build());
    }

    return ResponseEntity.status(response.status())
        .header(
            HttpHeaders.SET_COOKIE,
            cookiesOf(response).map(ResponseCookie::toString).toArray(String[]::new))
        .body(body.build());
  }

  private Stream<ResponseCookie> cookiesOf(RefreshResponse response) {
    var session =
        Stream.of(
            cookieWriter.accessCookie(response.accessToken().value()),
            cookieWriter.refreshCookie(response.rawRefreshToken()));
    var knownClient =
        Stream.ofNullable(response.knownClientToken()).map(cookieWriter::knownClientCookie);
    return Stream.of(session, knownClient, response.expiredCookies().stream())
        .flatMap(Function.identity());
  }

  /** Writes only the access credential, for scope changes or a superseded refresh replay. */
  public ResponseEntity<AuthTokensResponse> accessOnly(
      AccessToken accessToken, boolean cookieMode) {
    var body = bodyOf(accessToken);
    if (!cookieMode) {
      return ResponseEntity.ok(body.accessToken(accessToken.value()).build());
    }

    return ResponseEntity.ok()
        .header(HttpHeaders.SET_COOKIE, cookieWriter.accessCookie(accessToken.value()).toString())
        .body(body.build());
  }

  private static AuthTokensResponse.AuthTokensResponseBuilder bodyOf(AccessToken accessToken) {
    return AuthTokensResponse.builder()
        .accessTokenExpiresAt(accessToken.expiresAt())
        .scope(accessToken.scope().claimValue());
  }

  /** Carries the raw refresh token to the writer once; neither string form renders it. */
  @Builder
  public record RefreshResponse(
      HttpStatus status,
      AccessToken accessToken,
      String rawRefreshToken,
      KnownClientToken knownClientToken,
      List<ResponseCookie> expiredCookies,
      boolean cookieMode,
      String recoveryCode) {

    public RefreshResponse {
      expiredCookies = expiredCookies == null ? List.of() : List.copyOf(expiredCookies);
    }

    public static class RefreshResponseBuilder {

      @Override
      public String toString() {
        return "RefreshResponseBuilder[status=%s, rawRefreshToken=REDACTED, cookieMode=%s]"
            .formatted(status, cookieMode);
      }
    }

    @Override
    public String toString() {
      return "RefreshResponse[status=%s, accessToken=%s, rawRefreshToken=REDACTED, cookieMode=%s]"
          .formatted(status, accessToken, cookieMode);
    }
  }
}
