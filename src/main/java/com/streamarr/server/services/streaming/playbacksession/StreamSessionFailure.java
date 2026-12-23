package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.Set;
import lombok.NonNull;

/** Why a stream session of a playback session failed, as a worker or the client reported it. */
sealed interface StreamSessionFailure {
  StreamSessionRegistration registration();

  record ClientReportedFormatError(
      @NonNull StreamSessionRegistration registration, @NonNull PlaybackFormatFailure reason)
      implements StreamSessionFailure {}

  record CopyFailed(
      @NonNull StreamSessionRegistration registration, @NonNull PlaybackSessionFailure reason)
      implements StreamSessionFailure {}

  /** Every other format attempt would fail the same way. */
  record TranscodeFailedTerminally(
      @NonNull StreamSessionRegistration registration, @NonNull PlaybackSessionFailure reason)
      implements StreamSessionFailure {}

  /** {@code streamIndexes} end early in every later format attempt (ADR 0094). */
  record CopiedStreamsWithoutSamples(
      @NonNull StreamSessionRegistration registration,
      @NonNull Set<Integer> streamIndexes,
      boolean namesCopiedVideoOrMultiplexedTrack)
      implements StreamSessionFailure {}

  /** The hardware encoder of the variant that the player requests failed (ADR 0044). */
  record RequestedVariantHardwareEncoderFailed(@NonNull StreamSessionRegistration registration)
      implements StreamSessionFailure {}
}
