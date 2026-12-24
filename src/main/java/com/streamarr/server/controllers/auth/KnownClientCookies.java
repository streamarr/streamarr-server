package com.streamarr.server.controllers.auth;

import com.streamarr.server.services.auth.KnownClientToken;
import com.streamarr.server.services.auth.KnownClientTokenService;
import com.streamarr.server.web.AuthCookies;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/** The known-client cookies in one browser, one for each Account that has signed in there. */
@Component
@RequiredArgsConstructor
public class KnownClientCookies {

  // The browser sends every one of them at login, and Tomcat refuses headers above 8 KB in total.
  private static final int KEPT_FOR_OTHER_ACCOUNTS = 8;

  private final KnownClientTokenService knownClientTokens;
  private final AuthCookieWriter cookieWriter;

  public List<String> tokensIn(HttpServletRequest request) {
    return cookiesIn(request).map(Cookie::getValue).toList();
  }

  /** Expires what this browser should drop as it stores the new token of the signed-in Account. */
  public List<ResponseCookie> expiredAfterLogin(
      HttpServletRequest request, KnownClientToken newToken) {
    var replaced = AuthCookies.knownClientCookie(newToken.accountId());
    var others = cookiesIn(request).filter(cookie -> !replaced.equals(cookie.getName())).toList();
    var kept =
        others.stream()
            .flatMap(this::verified)
            .sorted(Comparator.comparing(VerifiedCookie::issuedAt).reversed())
            .limit(KEPT_FOR_OTHER_ACCOUNTS)
            .map(VerifiedCookie::name)
            .collect(Collectors.toUnmodifiableSet());
    return others.stream()
        .map(Cookie::getName)
        .filter(Predicate.not(kept::contains))
        .map(cookieWriter::expiredKnownClientCookie)
        .toList();
  }

  private Stream<VerifiedCookie> verified(Cookie cookie) {
    return knownClientTokens.verify(cookie.getValue()).stream()
        .map(client -> new VerifiedCookie(cookie.getName(), client.issuedAt()));
  }

  private static Stream<Cookie> cookiesIn(HttpServletRequest request) {
    return Stream.ofNullable(request.getCookies())
        .flatMap(Stream::of)
        .filter(cookie -> AuthCookies.isKnownClientCookie(cookie.getName()));
  }

  private record VerifiedCookie(String name, Instant issuedAt) {}
}
