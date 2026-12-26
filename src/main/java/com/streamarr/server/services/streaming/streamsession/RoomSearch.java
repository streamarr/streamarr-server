package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import lombok.NonNull;

/** The look for another stream session's left variant that frees what a start lacks (ADR 0089). */
record RoomSearch(
    @NonNull UUID streamSessionId,
    @NonNull SlotShortage shortage,
    @NonNull BooleanSupplier stillNeeded) {

  RoomSearch where(Predicate<ExecutionTargetId> workers) {
    return new RoomSearch(streamSessionId, shortage.on(workers), stillNeeded);
  }
}
