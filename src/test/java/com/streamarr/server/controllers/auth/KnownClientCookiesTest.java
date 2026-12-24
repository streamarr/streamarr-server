package com.streamarr.server.controllers.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.auth.KnownClientToken;
import com.streamarr.server.services.auth.KnownClientTokenService;
import com.streamarr.server.support.TokenTestSupport;
import com.streamarr.server.web.AuthCookiePolicy;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseCookie;
import org.springframework.mock.web.MockHttpServletRequest;

@Tag("UnitTest")
@DisplayName("Known Client Cookies Tests")
class KnownClientCookiesTest {

  private static final Duration TOKEN_LIFETIME =
      TokenTestSupport.tokenProperties().knownClientTokenTtl();

  private final MutableClock clock = new MutableClock();
  private final KnownClientTokenService tokens = TokenTestSupport.knownClientTokens(clock);
  private final KnownClientCookies cookies =
      new KnownClientCookies(
          tokens,
          new AuthCookieWriter(TokenTestSupport.tokenProperties(), AuthCookiePolicy.SECURE));

  @Test
  @DisplayName("Should read every known-client token when other cookies ride the same login")
  void shouldReadEveryKnownClientTokenWhenOtherCookiesRideSameLogin() {
    var first = cookieOf(newToken());
    var second = cookieOf(newToken());

    var presented =
        cookies.tokensIn(requestWith(first, new Cookie("streamarr_access", "access"), second));

    assertThat(presented).containsExactly(first.getValue(), second.getValue());
  }

  @Test
  @DisplayName("Should read no token when the request has no cookies")
  void shouldReadNoTokenWhenRequestHasNoCookies() {
    var request = new MockHttpServletRequest();

    assertThat(cookies.tokensIn(request)).isEmpty();
    assertThat(cookies.expiredAfterLogin(request, newToken())).isEmpty();
  }

  @Test
  @DisplayName("Should expire the oldest cookies when more than eight belong to other Accounts")
  void shouldExpireOldestCookiesWhenMoreThanEightBelongToOtherAccounts() {
    var signingIn = UUID.randomUUID();
    var ownEarlierCookie = cookieOf(tokens.issue(signingIn, UUID.randomUUID()));
    var oldestFirst = Stream.generate(this::cookieIssuedLater).limit(10).toList();
    var presented =
        Stream.concat(Stream.of(ownEarlierCookie), oldestFirst.reversed().stream())
            .toArray(Cookie[]::new);

    var expired =
        cookies.expiredAfterLogin(
            requestWith(presented), tokens.issue(signingIn, UUID.randomUUID()));

    assertThat(expired)
        .extracting(ResponseCookie::getName)
        .containsExactlyInAnyOrder(oldestFirst.get(0).getName(), oldestFirst.get(1).getName());
  }

  @Test
  @DisplayName("Should expire a cookie when its token no longer verifies")
  void shouldExpireCookieWhenItsTokenNoLongerVerifies() {
    var outlived = cookieOf(newToken());
    clock.advance(TOKEN_LIFETIME);
    var valid = cookieOf(newToken());
    var unreadable = new Cookie("streamarr_known_client_unreadable", "not a token");

    var expired = cookies.expiredAfterLogin(requestWith(outlived, valid, unreadable), newToken());

    assertThat(expired)
        .extracting(ResponseCookie::getName)
        .containsExactly(outlived.getName(), unreadable.getName());
    assertThat(expired)
        .allSatisfy(cookie -> assertThat(cookie.getMaxAge()).isEqualTo(Duration.ZERO));
  }

  @Test
  @DisplayName("Should leave the signed-in Account's cookie alone when its token is out of date")
  void shouldLeaveSignedInAccountsCookieAloneWhenItsTokenIsOutOfDate() {
    var newToken = newToken();
    var outdated = new Cookie("streamarr_known_client_" + newToken.accountId(), "not a token");

    // The response stores the new token under this name, so expiring it would drop that too.
    assertThat(cookies.expiredAfterLogin(requestWith(outdated), newToken)).isEmpty();
  }

  private Cookie cookieIssuedLater() {
    clock.advance(Duration.ofMinutes(1));
    return cookieOf(newToken());
  }

  private KnownClientToken newToken() {
    return tokens.issue(UUID.randomUUID(), UUID.randomUUID());
  }

  private static Cookie cookieOf(KnownClientToken token) {
    return new Cookie("streamarr_known_client_" + token.accountId(), token.value());
  }

  private static MockHttpServletRequest requestWith(Cookie... presented) {
    var request = new MockHttpServletRequest();
    request.setCookies(presented);
    return request;
  }
}
