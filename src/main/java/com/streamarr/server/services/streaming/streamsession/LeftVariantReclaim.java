package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import java.util.Optional;
import lombok.NonNull;

// What one recovery pass may do about another stream session's left variant. The first pass may
// ask for room, and a pass after the caller's stop knows what that stop freed.
sealed interface LeftVariantReclaim {

  record MayAskForRoom() implements LeftVariantReclaim {}

  record NothingStopped() implements LeftVariantReclaim {}

  // An encode stopped on a worker that refused as full, so every full worker gets its try.
  record FreedRoomForAnEncode() implements LeftVariantReclaim {}

  // A left copy stopped on the worker that refused, so the next replacement attempt tries that
  // worker once more, even when recovery has already tried it.
  record FreedACopyPlace(@NonNull ExecutionTargetId refusingWorker) implements LeftVariantReclaim {}

  static LeftVariantReclaim afterStop(VariantLifecycle.NeedsRoom needsRoom, boolean stopped) {
    if (!stopped) {
      return new NothingStopped();
    }

    if (needsRoom.copyClaim().isEmpty()) {
      return new FreedRoomForAnEncode();
    }

    // A copy place shortage names only the refusing worker.
    return new FreedACopyPlace(needsRoom.shortage().usableTargets().iterator().next());
  }

  default boolean mayAskForRoom() {
    return this instanceof MayAskForRoom;
  }

  default boolean madeRoom() {
    return switch (this) {
      case FreedRoomForAnEncode _, FreedACopyPlace _ -> true;
      case MayAskForRoom _, NothingStopped _ -> false;
    };
  }

  default Optional<ExecutionTargetId> retryTarget() {
    return switch (this) {
      case FreedACopyPlace(var refusingWorker) -> Optional.of(refusingWorker);
      case MayAskForRoom _, NothingStopped _, FreedRoomForAnEncode _ -> Optional.empty();
    };
  }
}
