package com.streamarr.server.services.streaming.playbacksession;

import static java.util.stream.Collectors.toUnmodifiableSet;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.services.streaming.decision.VideoFormatConstraint;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.NonNull;

/**
 * What a playback session learned from its failures, which no new stream session resets (ADR 0052).
 * Its entries only grow: no method removes or replaces an entry.
 */
@Builder(toBuilder = true, access = AccessLevel.PRIVATE)
record FormatFailureHistory(
    @NonNull Set<FailedEntry> failedFormatAttempts,
    // Copied streams without samples, which every later decision treats as ending early (ADR 0094).
    @NonNull Set<Integer> streamsEndingEarly,
    // The codec families that no later format attempt encodes on a hardware encoder (ADR 0100).
    @NonNull Set<String> excludedHardwareEncodeCodecFamilies,
    int formatAttemptsSpent) {

  FormatFailureHistory {
    if (formatAttemptsSpent < 1) {
      throw new IllegalArgumentException("The first format attempt counts against the budget");
    }

    failedFormatAttempts = Set.copyOf(failedFormatAttempts);
    streamsEndingEarly = Set.copyOf(streamsEndingEarly);
    excludedHardwareEncodeCodecFamilies = Set.copyOf(excludedHardwareEncodeCodecFamilies);
  }

  private record FailedEntry(FailedFormatAttempt failed, PlayingChoice playing) {}

  /** The history before any failure. The first format attempt counts against the budget. */
  static FormatFailureHistory none() {
    return builder()
        .failedFormatAttempts(Set.of())
        .streamsEndingEarly(Set.of())
        .excludedHardwareEncodeCodecFamilies(Set.of())
        .formatAttemptsSpent(1)
        .build();
  }

  /** A format attempt failed while it played the {@code playing} choice. */
  FormatFailureHistory withFailedFormatAttempt(
      @NonNull FailedFormatAttempt failed, @NonNull PlayingChoice playing) {
    var entry = Set.of(new FailedEntry(failed, playing));
    return toBuilder().failedFormatAttempts(union(failedFormatAttempts, entry)).build();
  }

  FormatFailureHistory withStreamsEndingEarly(@NonNull Set<Integer> streams) {
    return toBuilder().streamsEndingEarly(union(streamsEndingEarly, streams)).build();
  }

  /** The hardware encoder of {@code codecFamily} failed or refused an encode (ADR 0100). */
  FormatFailureHistory withFailedHardwareEncoder(@NonNull String codecFamily) {
    return toBuilder()
        .excludedHardwareEncodeCodecFamilies(
            union(excludedHardwareEncodeCodecFamilies, Set.of(codecFamily)))
        .build();
  }

  /**
   * A format attempt that counts against the budget. A track switch's format attempt does not (ADR
   * 0043), nor does a software continuation after a hardware encoder failure (ADR 0044).
   */
  FormatFailureHistory withASpentFormatAttempt() {
    return toBuilder().formatAttemptsSpent(formatAttemptsSpent + 1).build();
  }

  /** A format attempt that never started gives back the format attempt that it spent. */
  FormatFailureHistory withAFormatAttemptGivenBack() {
    return toBuilder().formatAttemptsSpent(formatAttemptsSpent - 1).build();
  }

  private static <T> Set<T> union(Set<T> held, Set<T> added) {
    return Stream.concat(held.stream(), added.stream()).collect(toUnmodifiableSet());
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
