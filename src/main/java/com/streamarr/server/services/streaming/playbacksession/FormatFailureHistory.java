package com.streamarr.server.services.streaming.playbacksession;

import static java.util.stream.Collectors.toUnmodifiableSet;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.services.streaming.decision.ExcludedEncodes;
import java.util.List;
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
    // An encode that replaced a copy failed, so no later encode replaces one (ADR 0104).
    boolean copyPlaysOverTheUploadBudget,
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

  /**
   * A format attempt failed while it played the {@code playing} choice. The budget never refuses
   * playback, so one failure of an encode that replaced a copy is enough (ADR 0104).
   */
  FormatFailureHistory withFailedFormatAttempt(
      @NonNull FailedFormatAttempt failed, @NonNull PlayingChoice playing) {
    var entry = Set.of(new FailedEntry(failed, playing));
    return toBuilder()
        .failedFormatAttempts(union(failedFormatAttempts, entry))
        .copyPlaysOverTheUploadBudget(copyPlaysOverTheUploadBudget || failed.replacedACopy())
        .build();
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

  /** An encode that replaced a copy failed in a way that rules out no format (ADR 0104). */
  FormatFailureHistory withTheCopyOverTheUploadBudget() {
    return toBuilder().copyPlaysOverTheUploadBudget(true).build();
  }

  /**
   * A format attempt that counts against the budget. A track switch's format attempt does not (ADR
   * 0043), nor does a software continuation after a hardware encoder failure (ADR 0044), nor the
   * copy alone after a lower variant (ADR 0086) or the encode that replaced it (ADR 0104) failed.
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
   * outputs that the recovery policy moves past, whether it failed now or long ago. An encode that
   * replaced a copy rules no copy out (ADR 0104).
   */
  VideoFormatConstraint videoFormatConstraint() {
    var constraint = VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE;
    for (var entry : failedFormatAttempts) {
      if (!entry.failed().replacedACopy()
          && FormatRecoveryPolicy.nextAfter(entry.playing(), entry.failed())
              instanceof NextFormatAttempt.Another another) {
        constraint = constraint.narrowerOf(another.constraint());
      }
    }

    return constraint;
  }

  /** The codec family of each failed 8-bit SDR encode, which no later format attempt encodes. */
  Set<String> excludedEncodeCodecFamilies() {
    return excludedEncodes().codecFamilies();
  }

  /**
   * The format of each failed HDR or 10-bit encode, which no later format attempt encodes in any
   * codec family.
   */
  Set<EncodeFormat> excludedEncodeFormats() {
    return excludedEncodes().formats();
  }

  private ExcludedEncodes excludedEncodes() {
    var excluded = ExcludedEncodes.none();
    for (var encode : failedEncodes()) {
      excluded = excluded.afterAFailed(encode.codecFamily(), encode.format());
    }

    return excluded;
  }

  private List<FailedFormatAttempt.Encode> failedEncodes() {
    return failedFormatAttempts.stream()
        .flatMap(entry -> failedEncodeOf(entry.failed().output()).stream())
        .toList();
  }

  // An 8-bit SDR encode without a software continuation failed only on the hardware encoder, which
  // the history keeps out by itself. A software encoder of its codec family can be free later.
  private static Optional<FailedFormatAttempt.Encode> failedEncodeOf(
      FailedFormatAttempt.Output output) {
    return switch (output) {
      case FailedFormatAttempt.Encode encode -> Optional.of(encode);
      case FailedFormatAttempt.EncodeWithoutSoftwareContinuation(var encode) ->
          Optional.of(encode).filter(failed -> !failed.format().equals(EncodeFormat.SDR_8_BIT));
      case FailedFormatAttempt.DirectPlay _,
          FailedFormatAttempt.Copy _,
          FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase _ ->
          Optional.empty();
    };
  }
}
