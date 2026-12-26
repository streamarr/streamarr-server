package com.streamarr.server.services.events.auth;

import com.streamarr.server.domain.auth.ChangedShare;
import com.streamarr.server.domain.auth.ShareAction;
import java.time.Instant;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * A write changed one share, or is about to delete it ({@code removal}). {@code liveBefore}: it was
 * pending or active until then, or is new. {@code changedAt} is the instant the write records on
 * the share and checks the share request's expiry against; a move or deletion has none.
 */
@Builder
public record ProfileShareChangedEvent(
    @NonNull ChangedShare share,
    boolean liveBefore,
    boolean removal,
    @NonNull ShareAction action,
    @NonNull Optional<Instant> changedAt) {

  /** A change after which the share is still stored, and that tells neither side anything. */
  public ProfileShareChangedEvent(ChangedShare share, boolean liveBefore) {
    this(share, liveBefore, false, new ShareAction.Other(), Optional.empty());
  }

  /** A change that tells neither side of the share anything: its deletion when {@code removal}. */
  public ProfileShareChangedEvent(ChangedShare share, boolean liveBefore, boolean removal) {
    this(share, liveBefore, removal, new ShareAction.Other(), Optional.empty());
  }

  /**
   * Whether the share was pending or active until this change and is over now. Of the removals,
   * that is true only for a share request whose time had run out before.
   */
  public boolean stoppedBeingLive() {
    return liveBefore && !share.status().isLive();
  }

  /**
   * A change that tells neither side anything and took no instant, unless the builder names them.
   */
  // Lombok builder defaults — its generated setters assign them
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class ProfileShareChangedEventBuilder {
    private ShareAction action = new ShareAction.Other();
    private Optional<Instant> changedAt = Optional.empty();
  }
}
