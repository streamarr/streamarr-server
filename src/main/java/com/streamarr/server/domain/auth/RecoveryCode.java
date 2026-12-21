package com.streamarr.server.domain.auth;

import java.util.Arrays;
import java.util.Objects;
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
  public boolean equals(Object other) {
    return other instanceof RecoveryCode(var otherAccountId, var otherId, var otherDigest)
        && accountId.equals(otherAccountId)
        && id.equals(otherId)
        && Arrays.equals(digest, otherDigest);
  }

  @Override
  public int hashCode() {
    return Objects.hash(accountId, id, Arrays.hashCode(digest));
  }

  @Override
  public String toString() {
    return "RecoveryCode[REDACTED]";
  }
}
