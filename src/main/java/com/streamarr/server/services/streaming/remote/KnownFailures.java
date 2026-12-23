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
 * What the server knows of the failed job attempts of one start of a stream session. It never
 * changes, so a reader without a lock sees one state of it: each change answers a new record.
 */
@Builder(toBuilder = true, access = AccessLevel.PRIVATE)
record KnownFailures(
    @NonNull Optional<TranscodeFailure> terminal,
    // The labels of the variants whose hardware encoder failed (ADR 0044).
    @NonNull Set<String> failedHardwareVariants,
    // The worker that refused a copy because its copy cap was full, by job attempt.
    @NonNull Map<UUID, ExecutionTargetId> refusedCopies,
    // The worker that refused an encode as full, by job attempt, until recovery takes it.
    @NonNull Map<UUID, ExecutionTargetId> refusedEncodes) {

  static final KnownFailures NONE =
      builder()
          .terminal(Optional.empty())
          .failedHardwareVariants(Set.of())
          .refusedCopies(Map.of())
          .refusedEncodes(Map.of())
          .build();

  KnownFailures {
    failedHardwareVariants = Set.copyOf(failedHardwareVariants);
    refusedCopies = Map.copyOf(refusedCopies);
    refusedEncodes = Map.copyOf(refusedEncodes);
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

  KnownFailures withRefusedEncode(UUID jobAttemptId, ExecutionTargetId refusing) {
    return toBuilder().refusedEncodes(with(refusedEncodes, jobAttemptId, refusing)).build();
  }

  private static Map<UUID, ExecutionTargetId> with(
      Map<UUID, ExecutionTargetId> refusals, UUID jobAttemptId, ExecutionTargetId refusing) {
    var added = new HashMap<>(refusals);
    added.put(jobAttemptId, refusing);
    return added;
  }

  KnownFailures withoutRefusedEncode(UUID jobAttemptId) {
    var refusals = new HashMap<>(refusedEncodes);
    refusals.remove(jobAttemptId);
    return toBuilder().refusedEncodes(refusals).build();
  }

  boolean hasHardwareEncoderFailed(String variantLabel) {
    return failedHardwareVariants.contains(variantLabel);
  }

  Optional<ExecutionTargetId> refusedCopy(UUID jobAttemptId) {
    return Optional.ofNullable(refusedCopies.get(jobAttemptId));
  }

  Optional<ExecutionTargetId> refusedEncode(UUID jobAttemptId) {
    return Optional.ofNullable(refusedEncodes.get(jobAttemptId));
  }
}
