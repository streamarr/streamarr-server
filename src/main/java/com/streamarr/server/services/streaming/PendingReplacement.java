package com.streamarr.server.services.streaming;

import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * The {@code planned} stream session that the viewer's choice of {@code track} starts to replace
 * {@code replacedId}, which plays {@code replacedOutput}. {@code failure} keeps it from completing,
 * and {@code heldBackFailure} is a failure of the replaced one that waits for it.
 */
@Builder(toBuilder = true)
record PendingReplacement(
    @NonNull PlannedStreamSession planned,
    UUID replacedId,
    FailedFormatAttempt.Output replacedOutput,
    ChosenTrack track,
    Optional<ReplacementFailure> failure,
    Optional<StreamSessionFailure> heldBackFailure) {

  UUID streamId() {
    return planned.streamSessionId();
  }

  PendingReplacement failedWith(ReplacementFailure reason) {
    return toBuilder().failure(Optional.of(reason)).build();
  }

  PendingReplacement holdingBack(StreamSessionFailure heldBack) {
    return toBuilder().heldBackFailure(Optional.of(heldBack)).build();
  }
}
