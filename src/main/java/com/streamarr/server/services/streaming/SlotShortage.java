package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import java.util.Set;
import lombok.NonNull;

// The slots that a start found taken, and the execution targets that can run the start. Stopping
// a left variant helps the start only when it frees each taken slot. A worker that refused a copy
// lacks a copy place, which only a copy frees.
record SlotShortage(
    boolean configuredTranscodeSlot,
    @NonNull WorkerSlot workerSlot,
    @NonNull Set<ExecutionTargetId> usableTargets) {

  enum WorkerSlot {
    NONE,
    JOB,
    COPY_PLACE
  }

  boolean any() {
    return configuredTranscodeSlot || workerSlot != WorkerSlot.NONE;
  }

  static SlotShortage withoutWorkerShortage(boolean configuredTranscodeSlot) {
    return new SlotShortage(configuredTranscodeSlot, WorkerSlot.NONE, Set.of());
  }

  static SlotShortage workerJobSlots(
      boolean configuredTranscodeSlot, Set<ExecutionTargetId> usableTargets) {
    return new SlotShortage(configuredTranscodeSlot, WorkerSlot.JOB, usableTargets);
  }

  // A replacement attempt bypasses the configured transcode limit.
  static SlotShortage forReplacementAttempt(Set<ExecutionTargetId> usableTargets) {
    return workerJobSlots(false, usableTargets);
  }

  static SlotShortage copyPlaceOn(ExecutionTargetId refusingWorker) {
    return new SlotShortage(false, WorkerSlot.COPY_PLACE, Set.of(refusingWorker));
  }
}
