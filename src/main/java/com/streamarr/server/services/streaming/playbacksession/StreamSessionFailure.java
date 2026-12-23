package com.streamarr.server.services.streaming.playbacksession;

import java.util.Set;
import java.util.UUID;
import lombok.NonNull;

/** Why a stream session of a playback session failed, as a worker or the client reported it. */
sealed interface StreamSessionFailure {
  UUID streamSessionId();

  record ClientReportedFormatError(
      @NonNull UUID streamSessionId, @NonNull PlaybackFormatFailure reason)
      implements StreamSessionFailure {}

  record CopyFailed(@NonNull UUID streamSessionId, @NonNull PlaybackSessionFailure reason)
      implements StreamSessionFailure {}

  /** Every other format attempt would fail the same way. */
  record TranscodeFailedTerminally(
      @NonNull UUID streamSessionId, @NonNull PlaybackSessionFailure reason)
      implements StreamSessionFailure {}

  /** {@code streamIndexes} end early in every later format attempt (ADR 0094). */
  record CopiedStreamsWithoutSamples(
      @NonNull UUID streamSessionId,
      @NonNull Set<Integer> streamIndexes,
      boolean namesCopiedVideoOrMultiplexedTrack)
      implements StreamSessionFailure {}

  /** The hardware encoder of the variant that the player requests failed (ADR 0044). */
  record RequestedVariantHardwareEncoderFailed(@NonNull UUID streamSessionId)
      implements StreamSessionFailure {}
}
