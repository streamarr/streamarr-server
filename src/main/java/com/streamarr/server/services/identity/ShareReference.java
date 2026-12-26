package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;

/**
 * The parties a share names: the Profile, the Household it is into, and the Account that requested
 * it, absent when the server made the share without a share request or that Account is deleted. It
 * carries no status: the share's status is read again when its parties load.
 */
public record ShareReference(
    @NonNull UUID shareId,
    @NonNull UUID profileId,
    @NonNull UUID householdId,
    @NonNull Optional<UUID> requestedBy) {

  public static ShareReference of(ProfileHouseholdShare share) {
    return new ShareReference(
        share.getId(),
        share.getProfileId(),
        share.getHouseholdId(),
        Optional.ofNullable(share.getRequestedByAccountId()));
  }
}
