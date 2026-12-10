package com.streamarr.server.services.streaming;

import java.util.Optional;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.NonNull;
import lombok.With;

/**
 * The {@code planned} stream session that the viewer's choice of {@code track} starts to replace
 * {@code replacedId}, which plays {@code replacedOutput}. {@code failure} keeps it from completing,
 * and {@code heldBackFailure} is a failure of the replaced one that waits for it.
 */
@Builder
record PendingReplacement(
    @NonNull PlannedStreamSession planned,
    UUID replacedId,
    FailedFormatAttempt.Output replacedOutput,
    ChosenTrack track,
    @With(AccessLevel.PRIVATE) Optional<ReplacementFailure> failure,
    @With(AccessLevel.PRIVATE) Optional<StreamSessionFailure> heldBackFailure) {

  UUID streamId() {
    return planned.streamSessionId();
  }

  PendingReplacement failedWith(ReplacementFailure reason) {
    return withFailure(Optional.of(reason));
  }

  PendingReplacement holdingBack(StreamSessionFailure heldBack) {
    return withHeldBackFailure(Optional.of(heldBack));
  }
}
