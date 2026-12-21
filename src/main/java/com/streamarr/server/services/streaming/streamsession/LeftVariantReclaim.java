package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import java.util.Optional;
import lombok.NonNull;

// What one recovery pass may do about another stream session's left variant. The first pass may
// ask for room; the pass after the caller's stop may not.
record LeftVariantReclaim(
    boolean mayAskForRoom, boolean madeRoom, @NonNull Optional<ExecutionTargetId> retryTarget) {

  static final LeftVariantReclaim FIRST_PASS =
      new LeftVariantReclaim(true, false, Optional.empty());

  private static final LeftVariantReclaim SPENT =
      new LeftVariantReclaim(false, false, Optional.empty());

  // A stop freed a job slot on a worker that refused as full, so every full worker gets its try.
  private static final LeftVariantReclaim FREED_JOB_SLOT =
      new LeftVariantReclaim(false, true, Optional.empty());

  // After a left copy stopped on the refusing worker, the next replacement attempt tries that
  // worker once more, even when recovery has already tried it. A copy place shortage names only
  // the refusing worker.
  static LeftVariantReclaim afterStop(VariantLifecycle.NeedsRoom needsRoom, boolean stopped) {
    if (!stopped) {
      return SPENT;
    }

    if (needsRoom.copyClaim().isEmpty()) {
      return FREED_JOB_SLOT;
    }

    return new LeftVariantReclaim(
        false, true, Optional.of(needsRoom.shortage().usableTargets().iterator().next()));
  }
}
