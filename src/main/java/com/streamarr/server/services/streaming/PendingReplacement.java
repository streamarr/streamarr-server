package com.streamarr.server.services.streaming;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import lombok.Builder;

/**
 * The stream session {@code streamId} that the viewer's choice of {@code track} starts to replace
 * {@code replacedId}, which plays {@code replacedOutput}. {@code failure} keeps it from completing,
 * and {@code heldBackRecovery} recovers from a failure of the replaced one meanwhile.
 */
@Builder(toBuilder = true)
record PendingReplacement(
    UUID streamId,
    UUID replacedId,
    FailedFormatAttempt.Output replacedOutput,
    ChosenTrack track,
    VideoFormatConstraint videoFormatConstraint,
    Optional<String> softwareEncodeCodecFamily,
    Optional<ReplacementFailure> failure,
    Optional<Function<PlaybackSession, Optional<FormatAttemptReservation>>> heldBackRecovery) {

  PendingReplacement failedWith(ReplacementFailure reason) {
    return toBuilder().failure(Optional.of(reason)).build();
  }

  PendingReplacement holdingBack(
      Function<PlaybackSession, Optional<FormatAttemptReservation>> recovery) {
    return toBuilder().heldBackRecovery(Optional.of(recovery)).build();
  }
}
