package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.LowerVariantEncode;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.playbacksession.FailedFormatAttempt.StreamSessionOutput;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;

/** Why a stream session of a playback session failed, as a worker or the client reported it. */
sealed interface StreamSessionFailure {
  StreamSessionRegistration registration();

  /** The copied streams that it names, which end early in every later format attempt (ADR 0094). */
  default Set<Integer> streamsWithoutSamples() {
    return switch (this) {
      case CopiedStreamsWithoutSamples(var _, var streamIndexes, var _) -> streamIndexes;
      case ClientReportedFormatError _,
          CopyFailed _,
          TranscodeFailedTerminally _,
          RequestedVariantHardwareEncoderFailed _,
          LowerVariantFailed _,
          NoWorkerRunsTheEncode _ ->
          Set.of();
    };
  }

  /**
   * Whether a switch's stream session that fails so before its first media segment returns to the
   * earlier track (ADR 0106). The others recover as they would after that segment.
   */
  default boolean returnsAStartingTrackSwitch() {
    return switch (this) {
      case ClientReportedFormatError _, CopyFailed _, TranscodeFailedTerminally _ -> true;
      case CopiedStreamsWithoutSamples _,
          RequestedVariantHardwareEncoderFailed _,
          LowerVariantFailed _,
          NoWorkerRunsTheEncode _ ->
          false;
    };
  }

  /**
   * This failure in a stream session that plays {@code output}. An encode in place of a copy copies
   * only audio, so its copied streams without samples rule no copied video out (ADR 0104).
   */
  default StreamSessionFailure in(@NonNull Optional<StreamSessionOutput> output) {
    var inPlaceOfACopy =
        FailedFormatAttempt.Encode.in(output)
            .filter(FailedFormatAttempt.Encode::replacedACopy)
            .isPresent();
    return inPlaceOfACopy && this instanceof CopiedStreamsWithoutSamples(var id, var streams, var _)
        ? new CopiedStreamsWithoutSamples(id, streams, false)
        : this;
  }

  /**
   * The failed format attempt that it names, given the output of the failed stream session when it
   * was ready.
   */
  default Optional<FailedFormatAttempt> failedFormatAttempt(
      @NonNull Optional<StreamSessionOutput> readyOutput) {
    return switch (this) {
      case ClientReportedFormatError(var _, var reason) ->
          Optional.of(
              failedAttempt(readyOutput, new PlaybackSessionFailure.FixedFormatFailed(reason)));
      case CopyFailed(var _, var reason) -> Optional.of(failedAttempt(readyOutput, reason));
      case CopiedStreamsWithoutSamples(var _, var _, var namesCopiedVideoOrMultiplexedTrack)
          when namesCopiedVideoOrMultiplexedTrack ->
          Optional.of(
              new FailedFormatAttempt(
                  new PlaybackSessionFailure.OutputMismatch(), new FailedFormatAttempt.Copy()));
      // A terminal failure outlives playback only when a track switch held it back or retired its
      // stream session, and a track switch starts only beside a ready stream session.
      case TranscodeFailedTerminally(var _, var reason) ->
          readyOutput.map(output -> new FailedFormatAttempt(reason, output));
      case CopiedStreamsWithoutSamples _,
          RequestedVariantHardwareEncoderFailed _,
          LowerVariantFailed _,
          NoWorkerRunsTheEncode _ ->
          Optional.empty();
    };
  }

  // A format attempt fails before it is ready only through a worker's report about a copy, and the
  // Dolby Vision conversion failure only from a profile 7 copy on a PQ base (#651), so that report
  // names a Dolby Vision copy on an HDR base.
  private static FailedFormatAttempt failedAttempt(
      Optional<StreamSessionOutput> readyOutput, PlaybackSessionFailure reason) {
    return new FailedFormatAttempt(
        reason, readyOutput.orElseGet(() -> outputOfAPendingCopy(reason)));
  }

  private static StreamSessionOutput outputOfAPendingCopy(PlaybackSessionFailure reason) {
    if (reason instanceof PlaybackSessionFailure.DolbyVisionConversionFailed) {
      return new FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase();
    }

    return new FailedFormatAttempt.Copy();
  }

  record ClientReportedFormatError(
      @NonNull StreamSessionRegistration registration, @NonNull PlaybackFormatFailure reason)
      implements StreamSessionFailure {}

  record CopyFailed(
      @NonNull StreamSessionRegistration registration, @NonNull PlaybackSessionFailure reason)
      implements StreamSessionFailure {}

  /**
   * Every other format attempt would fail the same way, but not a copy that the encode replaced.
   */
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

  /**
   * A lower variant that {@code encode} writes failed, which names no failure of the copy beside it
   * (ADR 0086).
   */
  record LowerVariantFailed(
      @NonNull StreamSessionRegistration registration, @NonNull LowerVariantEncode encode)
      implements StreamSessionFailure {}

  /**
   * No worker runs the encode that replaced a copy to meet the upload budget, which names no failed
   * format: each worker failed it, is full, or cannot encode it (ADR 0104).
   */
  record NoWorkerRunsTheEncode(@NonNull StreamSessionRegistration registration)
      implements StreamSessionFailure {}
}
