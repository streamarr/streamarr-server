package com.streamarr.server.controllers.auth;

import com.fasterxml.jackson.annotation.JsonInclude;

/** Empty in cookie mode, where the browser gets the token as a cookie. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PasswordResetResponse(String knownClientToken) {

  @Override
  public String toString() {
    return "PasswordResetResponse[REDACTED]";
  }
}
