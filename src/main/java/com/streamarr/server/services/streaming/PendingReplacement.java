package com.streamarr.server.services.streaming;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import lombok.Builder;
import lombok.NonNull;

/**
 * The {@code planned} stream session that the viewer's choice of {@code track} starts to replace
 * {@code replacedId}, which plays {@code replacedOutput}. {@code failure} keeps it from completing,
 * and {@code heldBackRecovery} recovers from a failure of the replaced one meanwhile.
 */
@Builder(toBuilder = true)
record PendingReplacement(
    @NonNull PlannedStreamSession planned,
    UUID replacedId,
    FailedFormatAttempt.Output replacedOutput,
    ChosenTrack track,
    Optional<ReplacementFailure> failure,
    Optional<Function<PlaybackSession, Optional<FormatAttemptReservation>>> heldBackRecovery) {

  UUID streamId() {
    return planned.streamSessionId();
  }

  PendingReplacement failedWith(ReplacementFailure reason) {
    return toBuilder().failure(Optional.of(reason)).build();
  }

  PendingReplacement holdingBack(
      Function<PlaybackSession, Optional<FormatAttemptReservation>> recovery) {
    return toBuilder().heldBackRecovery(Optional.of(recovery)).build();
  }
}
