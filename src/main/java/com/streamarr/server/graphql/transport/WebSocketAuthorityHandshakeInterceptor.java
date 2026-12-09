package com.streamarr.server.graphql.transport;

import com.streamarr.server.services.auth.StreamarrAuthenticationToken;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

/**
 * Replaces the handshake's security context with one whose token has no raw value: the GraphQL
 * handler keeps that context for the connection, so the access token would live as long as the
 * socket. Stores the token's expiry for {@link AccessBoundWebSocketHandler}.
 */
class WebSocketAuthorityHandshakeInterceptor implements HandshakeInterceptor {

  private static final String REDACTED_TOKEN_VALUE = "[redacted]";

  private final ThreadLocal<SecurityContext> requestContext = new ThreadLocal<>();

  @Override
  public boolean beforeHandshake(
      ServerHttpRequest request,
      ServerHttpResponse response,
      WebSocketHandler wsHandler,
      Map<String, Object> attributes) {
    var context = SecurityContextHolder.getContext();
    var opening = openingAccessToken(context);
    if (opening.isEmpty()) {
      response.setStatusCode(HttpStatus.UNAUTHORIZED);
      return false;
    }

    var authentication = opening.get().authentication();
    var jwt = opening.get().jwt();
    attributes.put(AccessBoundWebSocketHandler.ACCESS_EXPIRES_AT, jwt.getExpiresAt());
    requestContext.set(context);
    SecurityContextHolder.setContext(
        new SecurityContextImpl(
            new StreamarrAuthenticationToken(
                authentication.getPrincipal(), redacted(jwt), authentication.getAuthorities())));
    return true;
  }

  private static Optional<OpeningAccessToken> openingAccessToken(SecurityContext context) {
    if (!(context.getAuthentication() instanceof StreamarrAuthenticationToken authentication)) {
      return Optional.empty();
    }

    if (!(authentication.getCredentials() instanceof Jwt jwt)) {
      return Optional.empty();
    }

    if (jwt.getExpiresAt() == null) {
      return Optional.empty();
    }

    return Optional.of(new OpeningAccessToken(authentication, jwt));
  }

  @Override
  public void afterHandshake(
      ServerHttpRequest request,
      ServerHttpResponse response,
      WebSocketHandler wsHandler,
      Exception exception) {
    var context = requestContext.get();
    if (context == null) {
      return;
    }

    requestContext.remove();
    SecurityContextHolder.setContext(context);
  }

  private static Jwt redacted(Jwt jwt) {
    return Jwt.withTokenValue(REDACTED_TOKEN_VALUE)
        .headers(headers -> headers.putAll(jwt.getHeaders()))
        .claims(claims -> claims.putAll(jwt.getClaims()))
        .build();
  }

  private record OpeningAccessToken(StreamarrAuthenticationToken authentication, Jwt jwt) {}
}
