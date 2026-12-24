package com.streamarr.server.domain.auth;

import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A share that one write changed, with the status the write left it in. A share announced without
 * being written, as it is moved or deleted, carries its stored status, except that a deleted offer
 * whose time ran out carries EXPIRED.
 */
@Builder
public record ChangedShare(
    @NonNull UUID shareId,
    @NonNull UUID profileId,
    @NonNull UUID householdId,
    @NonNull ProfileShareStatus status) {

  public static ChangedShare of(ProfileHouseholdShare share) {
    return new ChangedShare(
        share.getId(), share.getProfileId(), share.getHouseholdId(), share.getStatus());
  }
}
