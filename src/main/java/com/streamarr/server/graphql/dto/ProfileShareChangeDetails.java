package com.streamarr.server.graphql.dto;

import com.streamarr.server.services.identity.ShareChange;
import java.time.Instant;
import java.util.UUID;
import lombok.NonNull;

/** A committed share change as the schema shows it. */
public record ProfileShareChangeDetails(@NonNull UUID shareId, @NonNull ChangedProfileShare share) {

  public static ProfileShareChangeDetails from(ShareChange change, Instant now) {
    return new ProfileShareChangeDetails(
        change.shareId(),
        change
            .share()
            .<ChangedProfileShare>map(share -> ProfileShareDetails.from(share, now))
            .orElseGet(() -> new RemovedProfileShare(change.shareId())));
  }
}
