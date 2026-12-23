package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import java.util.Set;
import lombok.NonNull;

// The slots that a start found taken, and the execution targets that can run the start. Stopping
// a left variant helps the start only when it frees each taken slot. A worker that refused a copy
// lacks a copy place, which only a copy frees.
record SlotShortage(@NonNull WorkerSlot workerSlot, @NonNull Set<ExecutionTargetId> usableTargets) {

  static final SlotShortage NONE = new SlotShortage(WorkerSlot.NONE, Set.of());

  enum WorkerSlot {
    NONE,
    JOB,
    COPY_PLACE
  }

  boolean any() {
    return workerSlot != WorkerSlot.NONE;
  }

  static SlotShortage workerJobSlots(Set<ExecutionTargetId> usableTargets) {
    return new SlotShortage(WorkerSlot.JOB, usableTargets);
  }

  static SlotShortage copyPlaceOn(ExecutionTargetId refusingWorker) {
    return new SlotShortage(WorkerSlot.COPY_PLACE, Set.of(refusingWorker));
  }
}
