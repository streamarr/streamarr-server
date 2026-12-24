package com.streamarr.server.config.security;

import com.streamarr.server.web.AuthCookiePolicy;
import com.streamarr.server.web.AuthCookies;
import com.streamarr.server.web.StreamarrBearerTokenResolver;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * Requires CSRF on an unsafe request that carries any Streamarr cookie, the CSRF cookie included,
 * and no bearer credential the resolver consumes on that route (ADR 0068). Matching auth cookies
 * alone would leave login CSRF open.
 */
final class StreamarrCookieCsrfMatcher implements RequestMatcher {

  private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "TRACE", "OPTIONS");

  private final Set<String> streamarrCookies;

  StreamarrCookieCsrfMatcher(AuthCookiePolicy cookiePolicy) {
    streamarrCookies =
        Set.of(
            AuthCookies.ACCESS_COOKIE,
            AuthCookies.REFRESH_COOKIE,
            cookiePolicy.getCsrfCookieName());
  }

  @Override
  public boolean matches(HttpServletRequest request) {
    if (SAFE_METHODS.contains(request.getMethod())) {
      return false;
    }
    if (hasBearerAuthorization(request)
        && StreamarrBearerTokenResolver.acceptsAuthorizationHeader(request)) {
      return false;
    }
    return hasStreamarrCookie(request);
  }

  private static boolean hasBearerAuthorization(HttpServletRequest request) {
    var authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
    var prefix = "Bearer ";
    return authorization != null
        && authorization.regionMatches(true, 0, prefix, 0, prefix.length())
        && !authorization.substring(prefix.length()).isBlank();
  }

  private boolean hasStreamarrCookie(HttpServletRequest request) {
    var cookies = request.getCookies();
    if (cookies == null) {
      return false;
    }

    return Arrays.stream(cookies).map(Cookie::getName).anyMatch(this::isStreamarrCookie);
  }

  private boolean isStreamarrCookie(String name) {
    return streamarrCookies.contains(name) || AuthCookies.isKnownClientCookie(name);
  }
}
