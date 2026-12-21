package com.streamarr.server.domain.auth;

import java.util.UUID;
import lombok.NonNull;

public record RecoveryCode(@NonNull UUID accountId, @NonNull UUID id, @NonNull byte[] digest) {
  public RecoveryCode {
    digest = digest.clone();
  }

  @Override
  public byte[] digest() {
    return digest.clone();
  }

  @Override
  public String toString() {
    return "RecoveryCode[REDACTED]";
  }
}
