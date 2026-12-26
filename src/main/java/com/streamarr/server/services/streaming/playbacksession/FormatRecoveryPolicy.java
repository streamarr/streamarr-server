package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import java.util.Optional;
import lombok.NonNull;

/**
 * Decides what follows a format failure of a playback session's current format attempt (ADR 0052,
 * ADR 0045). A worker's mismatch or a short copy would repeat in the copy with Dolby Vision
 * stripped, so those failures go straight to the encode.
 */
record FormatRecoveryPolicy(int maximumFormatAttempts) {
  private static final PlayingChoice AUTO_AFTER_A_FAILED_COPY =
      new PlayingChoice(VideoQuality.AUTO, Optional.of(PlaybackFormatChange.COPY_FAILED));
  private static final PlayingChoice AUTO_AFTER_A_FAILED_DIRECT_PLAY =
      new PlayingChoice(VideoQuality.AUTO, Optional.of(PlaybackFormatChange.DIRECT_PLAY_FAILED));

  FormatRecoveryPolicy {
    if (maximumFormatAttempts <= 0) {
      throw new IllegalArgumentException("Maximum format attempts must be positive");
    }
  }

  NextFormatAttempt after(
      @NonNull PlayingChoice choice, @NonNull FailedFormatAttempt failed, int formatAttemptCount) {
    var next = nextAfter(choice, failed);
    if (next instanceof NextFormatAttempt.Fail) {
      return next;
    }

    return withinBudget(next, failed, formatAttemptCount);
  }

  /**
   * What follows {@code failed} on {@code choice} when the budget still allows a format attempt.
   */
  static NextFormatAttempt nextAfter(
      @NonNull PlayingChoice choice, @NonNull FailedFormatAttempt failed) {
    if (failed.output() instanceof FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase
        && stripsDolbyVisionAfter(failed.reason())) {
      return new NextFormatAttempt.Another(
          VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE,
          choiceWhenStrippingDolbyVision(choice),
          choiceWhenEncodingAfterACopy(choice));
    }

    return switch (choice.playbackChoice()) {
      case AUTO -> NextFormatAttempt.Another.encoding(choice);
      case ORIGINAL -> afterOriginalsFailure(choice, failed);
      case LOW_360P, MEDIUM_480P, HIGH_720P, FULL_HD_1080P, UHD_4K ->
          afterAFixedQualitysFailure(choice, failed);
    };
  }

  private static boolean stripsDolbyVisionAfter(PlaybackSessionFailure reason) {
    return switch (reason) {
      case PlaybackSessionFailure.FixedFormatFailed _,
          PlaybackSessionFailure.DolbyVisionConversionFailed _ ->
          true;
      case PlaybackSessionFailure.OutputMismatch _,
          PlaybackSessionFailure.InvalidSpecification _,
          PlaybackSessionFailure.FirstSegmentOpenedLate _,
          PlaybackSessionFailure.AttemptsExhausted _,
          PlaybackSessionFailure.CreationRejected _,
          PlaybackSessionFailure.StartupFailed _,
          PlaybackSessionFailure.EndedByServerAdmin _ ->
          false;
    };
  }

  private static NextFormatAttempt afterOriginalsFailure(
      PlayingChoice choice, FailedFormatAttempt failed) {
    if (failed.output() instanceof FailedFormatAttempt.DirectPlay) {
      return new NextFormatAttempt.Another(
          VideoFormatConstraint.COPY_OR_ENCODE, choice, AUTO_AFTER_A_FAILED_DIRECT_PLAY);
    }

    return NextFormatAttempt.Another.encoding(choiceWhenEncodingAfterACopy(choice));
  }

  private static NextFormatAttempt afterAFixedQualitysFailure(
      PlayingChoice choice, FailedFormatAttempt failed) {
    return switch (failed.output()) {
      // SDR is better than no video, so a PQ or HLG encode that software could not continue
      // encodes again without its range. A 10-bit SDR one ends playback (ADR 0100).
      case FailedFormatAttempt.EncodeWithoutSoftwareContinuation(var encode)
          when encode.format().isHdr() ->
          NextFormatAttempt.Another.encoding(choice);
      case FailedFormatAttempt.Encode _, FailedFormatAttempt.EncodeWithoutSoftwareContinuation _ ->
          new NextFormatAttempt.Fail(failed.reason());
      case FailedFormatAttempt.DirectPlay _,
          FailedFormatAttempt.Copy _,
          FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase _ ->
          NextFormatAttempt.Another.encoding(choiceWhenEncodingAfterACopy(choice));
    };
  }

  // The stripped copy keeps the source's PQ or HLG base, so Auto announces nothing. Original and a
  // fixed quality stay selected.
  private static PlayingChoice choiceWhenStrippingDolbyVision(PlayingChoice choice) {
    if (choice.playbackChoice() == VideoQuality.AUTO) {
      return choice;
    }

    return new PlayingChoice(
        choice.playbackChoice(), Optional.of(PlaybackFormatChange.DOLBY_VISION_STRIPPED));
  }

  // Original's encode plays in Auto, and a fixed quality's encode keeps the fixed quality.
  private static PlayingChoice choiceWhenEncodingAfterACopy(PlayingChoice choice) {
    return switch (choice.playbackChoice()) {
      case AUTO -> choice;
      case ORIGINAL -> AUTO_AFTER_A_FAILED_COPY;
      case LOW_360P, MEDIUM_480P, HIGH_720P, FULL_HD_1080P, UHD_4K ->
          new PlayingChoice(choice.playbackChoice(), Optional.of(PlaybackFormatChange.COPY_FAILED));
    };
  }

  // A refusal for lack of capacity or a failed start tells the viewer to try again later, and the
  // spent budget blames the device, so that failure ends playback when no format attempt is left.
  private NextFormatAttempt withinBudget(
      NextFormatAttempt next, FailedFormatAttempt failed, int formatAttemptCount) {
    var exhausted = exhaustedBy(formatAttemptCount);
    if (exhausted.isEmpty()) {
      return next;
    }

    if (isTheServersOwn(failed.reason())) {
      return new NextFormatAttempt.Fail(failed.reason());
    }

    return new NextFormatAttempt.Fail(exhausted.get());
  }

  private static boolean isTheServersOwn(PlaybackSessionFailure reason) {
    return switch (reason) {
      case PlaybackSessionFailure.CreationRejected(var rejection) ->
          rejection instanceof CreateStreamSessionRejection.TranscodeCapacityUnavailable;
      case PlaybackSessionFailure.StartupFailed _ -> true;
      case PlaybackSessionFailure.OutputMismatch _,
          PlaybackSessionFailure.InvalidSpecification _,
          PlaybackSessionFailure.FirstSegmentOpenedLate _,
          PlaybackSessionFailure.DolbyVisionConversionFailed _,
          PlaybackSessionFailure.FixedFormatFailed _,
          PlaybackSessionFailure.AttemptsExhausted _,
          PlaybackSessionFailure.EndedByServerAdmin _ ->
          false;
    };
  }

  Optional<PlaybackSessionFailure> exhaustedBy(int formatAttemptCount) {
    if (formatAttemptCount >= maximumFormatAttempts) {
      return Optional.of(new PlaybackSessionFailure.AttemptsExhausted());
    }

    return Optional.empty();
  }
}
