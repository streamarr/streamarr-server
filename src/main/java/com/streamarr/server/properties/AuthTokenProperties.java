package com.streamarr.server.properties;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.util.List;
import lombok.Builder;
import org.hibernate.validator.constraints.time.DurationMax;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Builder
@Validated
@ConfigurationProperties(prefix = "auth.token")
public record AuthTokenProperties(
    String signingKey,
    // RFC 7519 iss claim; an HTTPS URL enables standard issuer-based JWKS resolution.
    String issuer,
    // RFC 9068 §2.2 aud claim: the resource identifier this server expects for itself.
    String audience,
    List<String> verificationKeys,
    // Bounded API staleness rides this ceiling (ADR 0016): revocation prevents renewal, and
    // access-token expiry bounds the residual authorization window.
    @NotNull @DurationMin(seconds = 0, inclusive = false) @DurationMax(minutes = 15)
        Duration accessTokenTtl,
    @NotNull @DurationMin(seconds = 0, inclusive = false) Duration refreshTokenTtl,
    @NotNull Duration knownClientTokenTtl,
    @NotNull @DurationMin Duration rotationGrace,
    @DurationMin(seconds = 0, inclusive = false) @DurationMax(minutes = 15)
        Duration reauthenticationWindow) {

  private static final String DEFAULT_ISSUER = "streamarr";
  private static final String DEFAULT_AUDIENCE = "streamarr";

  private static final Duration DEFAULT_REAUTHENTICATION_WINDOW = Duration.ofMinutes(5);
  private static final Duration DEFAULT_KNOWN_CLIENT_TOKEN_TTL = Duration.ofDays(365);

  public AuthTokenProperties {
    if (issuer == null || issuer.isBlank()) {
      issuer = DEFAULT_ISSUER;
    }

    if (knownClientTokenTtl == null) {
      knownClientTokenTtl = DEFAULT_KNOWN_CLIENT_TOKEN_TTL;
    }

    if (reauthenticationWindow == null) {
      reauthenticationWindow = DEFAULT_REAUTHENTICATION_WINDOW;
    }

    if (audience == null || audience.isBlank()) {
      audience = DEFAULT_AUDIENCE;
    }
  }

  /** A client whose session ended by expiry must still be known when its owner signs in again. */
  @AssertTrue(message = "known-client-token-ttl must be longer than the refresh token's lifetime")
  boolean isKnownClientLongerThanSession() {
    return refreshTokenTtl == null || knownClientTokenTtl.compareTo(refreshTokenTtl) > 0;
  }

  public static class AuthTokenPropertiesBuilder {

    @Override
    public String toString() {
      return "AuthTokenPropertiesBuilder[signingKey=[REDACTED], accessTokenTtl=%s, refreshTokenTtl=%s, knownClientTokenTtl=%s, rotationGrace=%s]"
          .formatted(accessTokenTtl, refreshTokenTtl, knownClientTokenTtl, rotationGrace);
    }
  }

  @Override
  public String toString() {
    return "AuthTokenProperties[signingKey=[REDACTED], accessTokenTtl=%s, refreshTokenTtl=%s, knownClientTokenTtl=%s, rotationGrace=%s]"
        .formatted(accessTokenTtl, refreshTokenTtl, knownClientTokenTtl, rotationGrace);
  }
}
