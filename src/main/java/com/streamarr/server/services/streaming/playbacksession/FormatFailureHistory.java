package com.streamarr.server.services.streaming.playbacksession;

import static java.util.stream.Collectors.toUnmodifiableSet;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.services.streaming.decision.VideoFormatConstraint;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import lombok.NonNull;

/**
 * What a playback session learned from its failures, which no new stream session resets (ADR 0052).
 * Its entries only grow: no method removes or replaces an entry.
 */
final class FormatFailureHistory {
  private final Set<FailedEntry> failedFormatAttempts = new HashSet<>();
  private final Set<Integer> streamsEndingEarly = new HashSet<>();
  private final Set<String> failedHardwareEncoderCodecFamilies = new HashSet<>();
  // The first format attempt counts against the budget.
  private int formatAttemptsSpent = 1;

  private record FailedEntry(FailedFormatAttempt failed, PlayingChoice playing) {}

  /** A format attempt that failed while it played the {@code playing} choice. */
  void addFailedFormatAttempt(@NonNull FailedFormatAttempt failed, @NonNull PlayingChoice playing) {
    failedFormatAttempts.add(new FailedEntry(failed, playing));
  }

  /**
   * Copied streams without samples, which every later decision treats as ending early (ADR 0094).
   */
  void addStreamsEndingEarly(@NonNull Set<Integer> streams) {
    streamsEndingEarly.addAll(streams);
  }

  /** The hardware encoder of {@code codecFamily} failed or refused an encode (ADR 0100). */
  void addFailedHardwareEncoder(@NonNull String codecFamily) {
    failedHardwareEncoderCodecFamilies.add(codecFamily);
  }

  /**
   * A format attempt that counts against the budget. A track switch's format attempt does not (ADR
   * 0043), nor does a software continuation after a hardware encoder failure (ADR 0044).
   */
  void spendFormatAttempt() {
    formatAttemptsSpent++;
  }

  /** A format attempt that never started gives back the format attempt that it spent. */
  void giveBackFormatAttempt() {
    formatAttemptsSpent--;
  }

  int formatAttemptsSpent() {
    return formatAttemptsSpent;
  }

  Set<Integer> streamsEndingEarly() {
    return Set.copyOf(streamsEndingEarly);
  }

  /** The codec families that no later format attempt encodes on a hardware encoder (ADR 0100). */
  Set<String> excludedHardwareEncodeCodecFamilies() {
    return Set.copyOf(failedHardwareEncoderCodecFamilies);
  }

  /**
   * What the failed format attempts leave a stream session to do with the video: each rules out the
   * outputs that the recovery policy moves past, whether it failed now or long ago.
   */
  VideoFormatConstraint videoFormatConstraint() {
    var constraint = VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE;
    for (var entry : failedFormatAttempts) {
      constraint =
          constraint.narrowerOf(
              constraintAfter(FormatRecoveryPolicy.nextAfter(entry.playing(), entry.failed())));
    }

    return constraint;
  }

  // A failure that ends playback leaves no format attempt to narrow.
  private static VideoFormatConstraint constraintAfter(NextFormatAttempt next) {
    return switch (next) {
      case NextFormatAttempt.Encode _ -> VideoFormatConstraint.ENCODE_ONLY;
      case NextFormatAttempt.CopyWithDolbyVisionStrippedOrEncode _ ->
          VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE;
      case NextFormatAttempt.CopyOrEncode _ -> VideoFormatConstraint.COPY_OR_ENCODE;
      case NextFormatAttempt.Fail _ -> VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE;
    };
  }

  /** The codec family of each failed 8-bit SDR encode, which no later format attempt encodes. */
  Set<String> excludedEncodeCodecFamilies() {
    return failedEncodes()
        .filter(encode -> encode.format().equals(EncodeFormat.SDR_8_BIT))
        .map(FailedFormatAttempt.Encode::codecFamily)
        .collect(toUnmodifiableSet());
  }

  /**
   * The format of each failed HDR or 10-bit encode, which no later format attempt encodes in any
   * codec family. Auto gives HDR up for SDR (#397) and can still try the codec family in 8-bit SDR.
   */
  Set<EncodeFormat> excludedEncodeFormats() {
    return failedEncodes()
        .map(FailedFormatAttempt.Encode::format)
        .filter(format -> !format.equals(EncodeFormat.SDR_8_BIT))
        .collect(toUnmodifiableSet());
  }

  private Stream<FailedFormatAttempt.Encode> failedEncodes() {
    return failedFormatAttempts.stream()
        .flatMap(entry -> failedEncodeOf(entry.failed().output()).stream());
  }

  private static Optional<FailedFormatAttempt.Encode> failedEncodeOf(
      FailedFormatAttempt.Output output) {
    return switch (output) {
      case FailedFormatAttempt.Encode encode -> Optional.of(encode);
      case FailedFormatAttempt.EncodeWithoutSoftwareContinuation(var encode) -> Optional.of(encode);
      case FailedFormatAttempt.DirectPlay _,
          FailedFormatAttempt.Copy _,
          FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase _ ->
          Optional.empty();
    };
  }
}
