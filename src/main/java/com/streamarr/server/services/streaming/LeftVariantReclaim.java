package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.NonNull;

// Whether a replacement attempt that found no free job slot, or whose copy a worker refused,
// asks its caller to stop another stream session's left variant and try once more. The caller
// stops it only after it has released its own session mutex.
final class LeftVariantReclaim {

  private final boolean allowed;
  // The job attempt of a refused copy whose reclaim this pass settles.
  private final UUID settledCopyAttempt;
  private ExecutionTargetId retryTarget;
  private SlotShortage requestedFor;
  private CopyClaim claim;

  private record CopyClaim(@NonNull UUID attempt, @NonNull Set<UUID> outstanding) {}

  private LeftVariantReclaim(
      boolean allowed, UUID settledCopyAttempt, ExecutionTargetId retryTarget) {
    this.allowed = allowed;
    this.settledCopyAttempt = settledCopyAttempt;
    this.retryTarget = retryTarget;
  }

  static LeftVariantReclaim allowed() {
    return new LeftVariantReclaim(true, null, null);
  }

  private static LeftVariantReclaim spent() {
    return new LeftVariantReclaim(false, null, null);
  }

  // After a left copy stopped on the refusing worker, the next replacement attempt tries that
  // worker once more, even when recovery has already tried it. A copy place shortage names only
  // the refusing worker.
  LeftVariantReclaim afterStop(boolean stopped) {
    if (claim == null) {
      return spent();
    }

    ExecutionTargetId target = null;
    if (stopped) {
      target = requestedFor.usableTargets().iterator().next();
    }

    return new LeftVariantReclaim(false, claim.attempt(), target);
  }

  boolean settles(UUID jobAttemptId) {
    return jobAttemptId.equals(settledCopyAttempt);
  }

  Optional<ExecutionTargetId> takeRetryTarget() {
    var target = Optional.ofNullable(retryTarget);
    retryTarget = null;
    return target;
  }

  boolean tryRequestForRefusedCopy(
      ExecutionTargetId refusingWorker, UUID jobAttemptId, Set<UUID> attempts) {
    if (!tryRequest(SlotShortage.copyPlaceOn(refusingWorker))) {
      return false;
    }

    claim = new CopyClaim(jobAttemptId, attempts);
    attempts.add(jobAttemptId);
    return true;
  }

  // Outside the mutex, even after teardown. Release only the original job attempt's claim.
  void release() {
    if (claim != null) {
      claim.outstanding().remove(claim.attempt());
    }
  }

  boolean tryRequest(@NonNull SlotShortage shortage) {
    if (allowed) {
      requestedFor = shortage;
    }

    return allowed;
  }

  Optional<SlotShortage> requested() {
    return Optional.ofNullable(requestedFor);
  }
}
