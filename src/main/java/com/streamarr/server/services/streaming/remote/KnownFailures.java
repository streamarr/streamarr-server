package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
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
    @NonNull Optional<TranscodeFailure> terminal,
    // The labels of the variants whose hardware encoder failed (ADR 0044).
    @NonNull Set<String> failedHardwareVariants,
    // The worker that refused a copy because its copy cap was full, by job attempt.
    @NonNull Map<UUID, ExecutionTargetId> refusedCopies,
    // The worker that refused an encode as full, by job attempt, until recovery takes it.
    @NonNull Map<UUID, ExecutionTargetId> startsRefusedAsFull,
    // The worker that stopped a job attempt to make room, by job attempt, until recovery takes it.
    @NonNull Map<UUID, ExecutionTargetId> stopsToMakeRoom) {

  static final KnownFailures NONE =
      builder()
          .terminal(Optional.empty())
          .failedHardwareVariants(Set.of())
          .refusedCopies(Map.of())
          .startsRefusedAsFull(Map.of())
          .stopsToMakeRoom(Map.of())
          .build();

  KnownFailures {
    failedHardwareVariants = Set.copyOf(failedHardwareVariants);
    refusedCopies = Map.copyOf(refusedCopies);
    startsRefusedAsFull = Map.copyOf(startsRefusedAsFull);
    stopsToMakeRoom = Map.copyOf(stopsToMakeRoom);
  }

  KnownFailures withTerminal(TranscodeFailure reason) {
    return toBuilder().terminal(Optional.of(reason)).build();
  }

  KnownFailures withFailedHardwareEncoderOf(String variantLabel) {
    var variants = new HashSet<>(failedHardwareVariants);
    variants.add(variantLabel);
    return toBuilder().failedHardwareVariants(variants).build();
  }

  KnownFailures withRefusedCopy(UUID jobAttemptId, ExecutionTargetId refusing) {
    return toBuilder().refusedCopies(with(refusedCopies, jobAttemptId, refusing)).build();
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

  Optional<ExecutionTargetId> refusedCopy(UUID jobAttemptId) {
    return Optional.ofNullable(refusedCopies.get(jobAttemptId));
  }

  Optional<ExecutionTargetId> startRefusedAsFull(UUID jobAttemptId) {
    return Optional.ofNullable(startsRefusedAsFull.get(jobAttemptId));
  }

  Optional<ExecutionTargetId> stopToMakeRoom(UUID jobAttemptId) {
    return Optional.ofNullable(stopsToMakeRoom.get(jobAttemptId));
  }
}
