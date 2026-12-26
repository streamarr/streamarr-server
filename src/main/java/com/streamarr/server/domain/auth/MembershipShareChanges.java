package com.streamarr.server.domain.auth;

import java.util.List;
import lombok.NonNull;

/**
 * What making a Profile's home availability its structural share changed: the share requests to
 * that Household that stopped waiting, because their time had run out or the structural share took
 * their place, and every other share it wrote. A share appears in one of the two only.
 */
public record MembershipShareChanges(
    @NonNull List<ChangedShare> shareRequestsStoppedWaiting,
    @NonNull List<ChangedShare> otherChanges) {

  public MembershipShareChanges {
    shareRequestsStoppedWaiting = List.copyOf(shareRequestsStoppedWaiting);
    otherChanges = List.copyOf(otherChanges);
  }
}
