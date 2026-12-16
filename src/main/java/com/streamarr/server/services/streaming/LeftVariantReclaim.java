package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;

// What one recovery pass may do about another stream session's left variant. The first pass may
// ask for room; the pass after the caller's stop may not, and settles the refused copy that asked.
record LeftVariantReclaim(
    boolean mayAskForRoom,
    @NonNull Optional<UUID> settledCopyAttempt,
    @NonNull Optional<ExecutionTargetId> retryTarget) {

  static final LeftVariantReclaim FIRST_PASS =
      new LeftVariantReclaim(true, Optional.empty(), Optional.empty());

  private static final LeftVariantReclaim SPENT =
      new LeftVariantReclaim(false, Optional.empty(), Optional.empty());

  // After a left copy stopped on the refusing worker, the next replacement attempt tries that
  // worker once more, even when recovery has already tried it. A copy place shortage names only
  // the refusing worker.
  static LeftVariantReclaim afterStop(VariantLifecycle.NeedsRoom needsRoom, boolean stopped) {
    var claim = needsRoom.copyClaim().orElse(null);
    if (claim == null) {
      return SPENT;
    }

    var retryTarget =
        stopped
            ? Optional.of(needsRoom.shortage().usableTargets().iterator().next())
            : Optional.<ExecutionTargetId>empty();
    return new LeftVariantReclaim(false, Optional.of(claim.attempt()), retryTarget);
  }

  boolean settles(UUID jobAttemptId) {
    return settledCopyAttempt.filter(jobAttemptId::equals).isPresent();
  }
}
