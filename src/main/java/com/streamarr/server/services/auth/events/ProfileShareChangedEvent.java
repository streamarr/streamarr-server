package com.streamarr.server.services.auth.events;

import com.streamarr.server.domain.auth.ChangedShare;
import lombok.NonNull;

/**
 * A write changed one share, or is about to delete it with its Profile or Household. {@code live}
 * says the share was pending or active when the change was made, the change that ends it included.
 * {@code removal} says the change is the share's deletion.
 */
public record ProfileShareChangedEvent(@NonNull ChangedShare share, boolean live, boolean removal) {

  /** A change after which the share is still stored. */
  public ProfileShareChangedEvent(@NonNull ChangedShare share, boolean live) {
    this(share, live, false);
  }

  /** Whether this change ended the share: it was pending or active until this change. */
  public boolean ended() {
    return live && !share.status().isLive();
  }
}
