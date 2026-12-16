package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import java.util.Optional;
import lombok.NonNull;

// What one recovery pass may do about another stream session's left variant. The first pass may
// ask for room; the pass after the caller's stop may not.
record LeftVariantReclaim(boolean mayAskForRoom, @NonNull Optional<ExecutionTargetId> retryTarget) {

  static final LeftVariantReclaim FIRST_PASS = new LeftVariantReclaim(true, Optional.empty());

  private static final LeftVariantReclaim SPENT = new LeftVariantReclaim(false, Optional.empty());

  // After a left copy stopped on the refusing worker, the next replacement attempt tries that
  // worker once more, even when recovery has already tried it. A copy place shortage names only
  // the refusing worker.
  static LeftVariantReclaim afterStop(VariantLifecycle.NeedsRoom needsRoom, boolean stopped) {
    if (needsRoom.copyClaim().isEmpty() || !stopped) {
      return SPENT;
    }

    return new LeftVariantReclaim(
        false, Optional.of(needsRoom.shortage().usableTargets().iterator().next()));
  }
}
