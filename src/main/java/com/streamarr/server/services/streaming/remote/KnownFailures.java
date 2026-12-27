package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.NonNull;

/**
 * What the server knows of the job attempts of one start of a stream session that failed, or that a
 * worker refused or stopped for lack of room. It never changes, so a reader without a lock sees one
 * state of it: each change answers a new record.
 */
@Builder(toBuilder = true, access = AccessLevel.PRIVATE)
record KnownFailures(
    // The failure that every replacement attempt would repeat. The default variant, such as a copy,
    // and the ladder, such as the copy's lower variants, run separate decisions (ADR 0050).
    @NonNull Optional<TranscodeFailure> terminalOfTheDefaultVariant,
    @NonNull Optional<TranscodeFailure> terminalOfTheLadder,
    // The labels of the variants whose hardware encoder failed (ADR 0044).
    @NonNull Set<String> failedHardwareVariants,
    // The worker that refused a start as full, by job attempt, until recovery takes it.
    @NonNull Map<UUID, ExecutionTargetId> startsRefusedAsFull,
    // The worker that stopped a job attempt to make room, by job attempt, until recovery takes it.
    @NonNull Map<UUID, ExecutionTargetId> stopsToMakeRoom) {

  static final KnownFailures NONE =
      builder()
          .terminalOfTheDefaultVariant(Optional.empty())
          .terminalOfTheLadder(Optional.empty())
          .failedHardwareVariants(Set.of())
          .startsRefusedAsFull(Map.of())
          .stopsToMakeRoom(Map.of())
          .build();

  KnownFailures {
    failedHardwareVariants = Set.copyOf(failedHardwareVariants);
    startsRefusedAsFull = Map.copyOf(startsRefusedAsFull);
    stopsToMakeRoom = Map.copyOf(stopsToMakeRoom);
  }

  KnownFailures withTerminal(String variantLabel, TranscodeFailure reason) {
    return StreamSession.defaultVariant().equals(variantLabel)
        ? toBuilder().terminalOfTheDefaultVariant(Optional.of(reason)).build()
        : toBuilder().terminalOfTheLadder(Optional.of(reason)).build();
  }

  Optional<TranscodeFailure> terminal(String variantLabel) {
    return StreamSession.defaultVariant().equals(variantLabel)
        ? terminalOfTheDefaultVariant
        : terminalOfTheLadder;
  }

  KnownFailures withFailedHardwareEncoderOf(String variantLabel) {
    var variants = new HashSet<>(failedHardwareVariants);
    variants.add(variantLabel);
    return toBuilder().failedHardwareVariants(variants).build();
  }

  KnownFailures withStartRefusedAsFull(UUID jobAttemptId, ExecutionTargetId refusing) {
    return toBuilder()
        .startsRefusedAsFull(with(startsRefusedAsFull, jobAttemptId, refusing))
        .build();
  }

  KnownFailures withStopToMakeRoom(UUID jobAttemptId, ExecutionTargetId stopping) {
    return toBuilder().stopsToMakeRoom(with(stopsToMakeRoom, jobAttemptId, stopping)).build();
  }

  private static Map<UUID, ExecutionTargetId> with(
      Map<UUID, ExecutionTargetId> workers, UUID jobAttemptId, ExecutionTargetId worker) {
    var added = new HashMap<>(workers);
    added.put(jobAttemptId, worker);
    return added;
  }

  KnownFailures withoutStartRefusedAsFull(UUID jobAttemptId) {
    return toBuilder().startsRefusedAsFull(without(startsRefusedAsFull, jobAttemptId)).build();
  }

  KnownFailures withoutStopToMakeRoom(UUID jobAttemptId) {
    return toBuilder().stopsToMakeRoom(without(stopsToMakeRoom, jobAttemptId)).build();
  }

  private static Map<UUID, ExecutionTargetId> without(
      Map<UUID, ExecutionTargetId> workers, UUID jobAttemptId) {
    var remaining = new HashMap<>(workers);
    remaining.remove(jobAttemptId);
    return remaining;
  }

  boolean hasHardwareEncoderFailed(String variantLabel) {
    return failedHardwareVariants.contains(variantLabel);
  }

  Optional<ExecutionTargetId> startRefusedAsFull(UUID jobAttemptId) {
    return Optional.ofNullable(startsRefusedAsFull.get(jobAttemptId));
  }

  Optional<ExecutionTargetId> stopToMakeRoom(UUID jobAttemptId) {
    return Optional.ofNullable(stopsToMakeRoom.get(jobAttemptId));
  }
}
