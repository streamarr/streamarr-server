package com.streamarr.server.services.auth;

import java.util.UUID;
import lombok.NonNull;

/** The token that lets one client of this Account sign in under a login limit of its own. */
public record KnownClientToken(@NonNull UUID accountId, @NonNull String value) {

  @Override
  public String toString() {
    return "KnownClientToken[accountId=%s, value=REDACTED]".formatted(accountId);
  }
}
