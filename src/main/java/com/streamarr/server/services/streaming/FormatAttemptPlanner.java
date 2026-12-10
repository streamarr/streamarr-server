package com.streamarr.server.services.streaming;

import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;

/** Plans each stream session of a playback session, with one entry point for each reason. */
final class FormatAttemptPlanner {

  private FormatAttemptPlanner() {}

  /** The encode that the recovery policy chose after a failed format attempt. */
  static PlannedStreamSession planAnEncodeAfterAFailure(
      @NonNull UUID streamSessionId, @NonNull NextFormatAttempt.Encode next) {
    return afterAFailure(streamSessionId, VideoFormatConstraint.ENCODE_ONLY)
        .playsWhenCopying(next.choice())
        .playsWhenEncoding(next.choice())
        .build();
  }

  /** The copy or encode that the recovery policy chose after a failed direct play. */
  static PlannedStreamSession planACopyOrEncodeAfterAFailure(
      @NonNull UUID streamSessionId, @NonNull NextFormatAttempt.CopyOrEncode next) {
    return afterAFailure(streamSessionId, VideoFormatConstraint.COPY_OR_ENCODE)
        .playsWhenCopying(next.whenCopying())
        .playsWhenEncoding(next.whenEncoding())
        .build();
  }

  /** The copy with Dolby Vision stripped, or the encode, after a failed Dolby Vision copy. */
  static PlannedStreamSession planACopyWithDolbyVisionStrippedOrEncodeAfterAFailure(
      @NonNull UUID streamSessionId,
      @NonNull NextFormatAttempt.CopyWithDolbyVisionStrippedOrEncode next) {
    return afterAFailure(
            streamSessionId, VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE)
        .playsWhenCopying(next.whenCopying())
        .playsWhenEncoding(next.whenEncoding())
        .build();
  }

  // A format attempt after a failure spends one (ADR 0052). It drops the software-only codec
  // family of the failed one, which epic streamarr/streamarr-server#1102 corrects.
  private static PlannedStreamSession.PlannedStreamSessionBuilder afterAFailure(
      UUID streamSessionId, VideoFormatConstraint constraint) {
    return PlannedStreamSession.builder()
        .streamSessionId(streamSessionId)
        .videoFormatConstraint(constraint)
        .softwareEncodeCodecFamily(Optional.empty())
        .spendsAFormatAttempt(true);
  }

  /**
   * The format attempt that replaces one with copied streams without samples. It keeps what the
   * current format attempt may do and plays, without direct play, and spends a format attempt.
   */
  static PlannedStreamSession planAfterCopiedStreamsWithoutSamples(
      @NonNull UUID streamSessionId, @NonNull PlaybackSessionState state) {
    return PlannedStreamSession.builder()
        .streamSessionId(streamSessionId)
        .videoFormatConstraint(state.videoFormatConstraint().withoutDirectPlay())
        .softwareEncodeCodecFamily(state.softwareEncodeCodecFamily())
        .playsWhenCopying(state.playing())
        .playsWhenEncoding(state.encodeChoice())
        .spendsAFormatAttempt(true)
        .build();
  }

  /**
   * The encode that continues {@code failed} on a software encoder of its codec family after its
   * hardware encoder failed. It spends no format attempt (ADR 0044).
   */
  static PlannedStreamSession planASoftwareContinuation(
      @NonNull UUID streamSessionId,
      @NonNull PlaybackSessionState state,
      @NonNull FailedFormatAttempt.Encode failed) {
    return PlannedStreamSession.builder()
        .streamSessionId(streamSessionId)
        .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
        .softwareEncodeCodecFamily(Optional.of(failed.codecFamily()))
        .playsWhenCopying(state.playing())
        .playsWhenEncoding(state.playing())
        .spendsAFormatAttempt(false)
        .build();
  }
}
