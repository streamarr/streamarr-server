package com.streamarr.server.services.streaming.playbacksession;

import static java.util.stream.Collectors.toUnmodifiableSet;

import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.playbacksession.PlannedStreamSession.BudgetUse;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.NonNull;

/**
 * What a playback session holds only until it adopts a starting stream session. A format attempt
 * can take the place of one that never started, so each fact ends with its start or its adoption.
 */
@Builder(toBuilder = true, access = AccessLevel.PRIVATE)
record PendingStart(
    // The reason that the format attempt before gives this one: its failure, or a track switch
    // that its player could not make in direct play.
    @NonNull Optional<DecisionReason> cause,
    @NonNull BudgetUse budgetUse,
    // Only a pending format attempt can be refused, so only the one after a failed software
    // continuation can still end playback with that continuation's failure.
    @NonNull Optional<PlaybackSessionFailure> failedContinuation,
    // A failed switch's stream session named HDR_NOT_KEPT and stored no media segment, so that SDR
    // never played. The next format attempt that starts keeps the name only if it plays SDR too.
    boolean hdrNotKeptNeverPlayed,
    // Each starting stream session whose hardware encoder failed. Its encode continues in software
    // once the playback session adopts it (ADR 0100).
    @NonNull Set<StreamSessionRegistration> failedHardwareEncoders) {

  PendingStart {
    if (failedContinuation.isPresent() && !recoversFromAFailedEncode(cause, budgetUse)) {
      throw new IllegalArgumentException(
          "Only a counted recovery from a failed encode can follow a failed software continuation");
    }

    failedHardwareEncoders = Set.copyOf(failedHardwareEncoders);
  }

  private static boolean recoversFromAFailedEncode(
      Optional<DecisionReason> cause, BudgetUse budgetUse) {
    return cause.equals(Optional.of(DecisionReason.ENCODE_FAILED))
        && budgetUse == BudgetUse.SPENDS_A_FORMAT_ATTEMPT;
  }

  // The format-failure history already counts the first format attempt, so its start spends none.
  static PendingStart none() {
    return builder()
        .cause(Optional.empty())
        .budgetUse(BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
        .failedContinuation(Optional.empty())
        .failedHardwareEncoders(Set.of())
        .build();
  }

  /** The start of {@code next}, which keeps what only an adoption settles. */
  PendingStart followedBy(
      @NonNull PlannedStreamSession next, @NonNull Optional<DecisionReason> cause) {
    return toBuilder()
        .cause(cause)
        .budgetUse(next.budgetUse())
        .failedContinuation(Optional.empty())
        .build();
  }

  /** What stays once the playback session adopted a stream session. */
  PendingStart afterTheAdoption() {
    return none().toBuilder().failedHardwareEncoders(failedHardwareEncoders).build();
  }

  PendingStart afterTheFailedContinuation(@NonNull PlaybackSessionFailure failure) {
    return toBuilder().failedContinuation(Optional.of(failure)).build();
  }

  PendingStart withHdrNotKeptNeverPlayed(boolean neverPlayed) {
    return toBuilder().hdrNotKeptNeverPlayed(neverPlayed).build();
  }

  PendingStart withTheFailedHardwareEncoderOf(@NonNull StreamSessionRegistration registration) {
    return toBuilder()
        .failedHardwareEncoders(
            Stream.concat(failedHardwareEncoders.stream(), Stream.of(registration))
                .collect(toUnmodifiableSet()))
        .build();
  }

  PendingStart withoutTheFailedHardwareEncoderOf(@NonNull StreamSessionRegistration registration) {
    return toBuilder()
        .failedHardwareEncoders(
            failedHardwareEncoders.stream()
                .filter(failed -> !failed.equals(registration))
                .collect(toUnmodifiableSet()))
        .build();
  }

  boolean hardwareEncoderFailedIn(@NonNull StreamSessionRegistration registration) {
    return failedHardwareEncoders.contains(registration);
  }
}
