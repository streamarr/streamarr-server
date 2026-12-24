package com.streamarr.server.domain.auth;

import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * One credential check's target and source. Every identifier belongs to the target that a limit
 * counts, and the address does not. A login by a known client counts toward that client's limit.
 */
@Builder
public record CredentialAttemptMetadata(
    @NonNull CredentialKind kind,
    UUID accountId,
    UUID profileId,
    UUID credentialId,
    UUID knownClientId,
    @NonNull String ipAddress) {

  public CredentialAttemptMetadata {
    var shape = Shape.of(kind);
    shape.account().check(kind, accountId, "accountId");
    shape.profile().check(kind, profileId, "profileId");
    shape.credential().check(kind, credentialId, "credentialId");
    if (knownClientId != null && kind != CredentialKind.ACCOUNT_LOGIN) {
      throw new IllegalArgumentException(kind + " target must not carry knownClientId");
    }

    if (knownClientId != null && (accountId == null || credentialId == null)) {
      throw new IllegalArgumentException("A known client requires accountId and credentialId");
    }
  }

  public boolean isResolved() {
    return accountId != null || profileId != null || credentialId != null;
  }

  private enum Presence {
    REQUIRED,
    OPTIONAL,
    ABSENT;

    void check(CredentialKind kind, UUID value, String name) {
      if (this == REQUIRED && value == null) {
        throw new IllegalArgumentException(kind + " target requires " + name);
      }

      if (this == ABSENT && value != null) {
        throw new IllegalArgumentException(kind + " target must not carry " + name);
      }
    }
  }

  /** Which identifiers a kind resolves by; the approver's Account keys device pairing codes. */
  private record Shape(Presence account, Presence profile, Presence credential) {

    static Shape of(CredentialKind kind) {
      return switch (kind) {
        case ACCOUNT_LOGIN -> new Shape(Presence.OPTIONAL, Presence.ABSENT, Presence.OPTIONAL);
        case ACCOUNT_PASSWORD_VERIFICATION ->
            new Shape(Presence.REQUIRED, Presence.ABSENT, Presence.OPTIONAL);
        case DEVICE_PAIRING_CODE -> new Shape(Presence.REQUIRED, Presence.ABSENT, Presence.ABSENT);
        case PROFILE_PIN -> new Shape(Presence.REQUIRED, Presence.REQUIRED, Presence.ABSENT);
        case ACCOUNT_INVITATION_CODE,
            PASSWORD_RESET_CODE,
            RECOVERY_CODE,
            PROFILE_MANAGER_INVITATION_CODE ->
            new Shape(Presence.ABSENT, Presence.ABSENT, Presence.OPTIONAL);
      };
    }
  }
}
