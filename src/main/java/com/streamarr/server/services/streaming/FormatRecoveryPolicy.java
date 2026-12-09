package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.VideoQuality;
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
    if (failed.output() instanceof FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase
        && stripsDolbyVisionAfter(failed.reason())) {
      return withinBudget(
          new NextFormatAttempt.CopyWithDolbyVisionStrippedOrEncode(
              choiceWhenStrippingDolbyVision(choice), choiceWhenEncodingAfterACopy(choice)),
          formatAttemptCount);
    }

    return switch (choice.playbackChoice()) {
      case AUTO -> encodeWithinBudget(choice, formatAttemptCount);
      case ORIGINAL -> afterOriginalsFailure(choice, failed, formatAttemptCount);
      case LOW_360P, MEDIUM_480P, HIGH_720P, FULL_HD_1080P, UHD_4K ->
          afterAFixedQualitysFailure(choice, failed, formatAttemptCount);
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
          PlaybackSessionFailure.StartupFailed _ ->
          false;
    };
  }

  private NextFormatAttempt afterOriginalsFailure(
      PlayingChoice choice, FailedFormatAttempt failed, int formatAttemptCount) {
    if (failed.output() instanceof FailedFormatAttempt.DirectPlay) {
      return withinBudget(
          new NextFormatAttempt.CopyOrEncode(choice, AUTO_AFTER_A_FAILED_DIRECT_PLAY),
          formatAttemptCount);
    }

    return encodeWithinBudget(choiceWhenEncodingAfterACopy(choice), formatAttemptCount);
  }

  private NextFormatAttempt afterAFixedQualitysFailure(
      PlayingChoice choice, FailedFormatAttempt failed, int formatAttemptCount) {
    if (failed.output() instanceof FailedFormatAttempt.Encode) {
      return new NextFormatAttempt.Fail(failed.reason());
    }

    return encodeWithinBudget(choiceWhenEncodingAfterACopy(choice), formatAttemptCount);
  }

  // Auto's recoveries are not announced. Original and a fixed quality stay selected.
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

  private NextFormatAttempt encodeWithinBudget(PlayingChoice next, int formatAttemptCount) {
    return withinBudget(new NextFormatAttempt.Encode(next), formatAttemptCount);
  }

  private NextFormatAttempt withinBudget(NextFormatAttempt next, int formatAttemptCount) {
    var exhausted = exhaustedBy(formatAttemptCount);
    if (exhausted.isPresent()) {
      return new NextFormatAttempt.Fail(exhausted.get());
    }

    return next;
  }

  // The failure that ends playback when a recovery that spends one format attempt would run over
  // the budget.
  Optional<PlaybackSessionFailure> exhaustedBy(int formatAttemptCount) {
    if (formatAttemptCount >= maximumFormatAttempts) {
      return Optional.of(new PlaybackSessionFailure.AttemptsExhausted());
    }

    return Optional.empty();
  }
}
