package com.streamarr.server.services.auth;

import java.util.List;
import lombok.Builder;
import lombok.NonNull;

@Builder
public record LoginCommand(
    String email,
    String password,
    String deviceName,
    List<String> knownClientTokens,
    @NonNull String ipAddress) {

  public LoginCommand {
    knownClientTokens = knownClientTokens == null ? List.of() : List.copyOf(knownClientTokens);
  }

  public static class LoginCommandBuilder {

    @Override
    public String toString() {
      return "LoginCommandBuilder[REDACTED]";
    }
  }

  @Override
  public String toString() {
    return "LoginCommand[email=%s, deviceName=%s, ipAddress=%s]"
        .formatted(email, deviceName, ipAddress);
  }
}
