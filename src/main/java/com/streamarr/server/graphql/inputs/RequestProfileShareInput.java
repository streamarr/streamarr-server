package com.streamarr.server.graphql.inputs;

public record RequestProfileShareInput(String profileId, String shareCode) {

  @Override
  public String toString() {
    return "RequestProfileShareInput[profileId=%s, shareCode=REDACTED]".formatted(profileId);
  }
}
