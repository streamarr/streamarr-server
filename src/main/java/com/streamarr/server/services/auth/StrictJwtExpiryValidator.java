package com.streamarr.server.services.auth;

import java.time.Clock;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Requires {@code exp} and allows no leeway, because access-token expiry bounds revocation. Only a
 * past-expiry failure in the chain may contain "expired": RestAuthenticationEntryPoint maps it to
 * EXPIRED_TOKEN, and every other failure to INVALID_TOKEN.
 */
public class StrictJwtExpiryValidator implements OAuth2TokenValidator<Jwt> {

  private final Clock clock;

  public StrictJwtExpiryValidator(Clock clock) {
    this.clock = clock;
  }

  @Override
  public OAuth2TokenValidatorResult validate(Jwt token) {
    var expiresAt = token.getExpiresAt();
    if (expiresAt == null) {
      return failure("Token has no expiry claim.");
    }
    if (!clock.instant().isBefore(expiresAt)) {
      return failure("Token is expired.");
    }
    return OAuth2TokenValidatorResult.success();
  }

  private static OAuth2TokenValidatorResult failure(String description) {
    return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", description, null));
  }
}
