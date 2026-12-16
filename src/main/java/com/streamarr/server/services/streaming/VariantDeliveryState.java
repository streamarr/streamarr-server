package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntPredicate;
import java.util.stream.Stream;

/** Recovery progress and attempted targets, accessed only under the lifecycle's session mutex. */
final class VariantDeliveryState {
  private UUID trackedAttemptId;
  private int runStart;
  private int frontier;
  private int frontierAtRunStart;
  private Instant lastProgressAt = Instant.EPOCH;
  private boolean reportedProgress;
  private boolean waitsForJobSlot;
  private final Set<ExecutionTargetId> attemptedSinceProgress = new LinkedHashSet<>();
  private final Set<ExecutionTargetId> refusedSinceProgress = new LinkedHashSet<>();

  void syncProgress(TranscodeHandle handle, IntPredicate frontierSegmentExists, Instant now) {
    followAttempt(handle, now);

    var advanced = false;
    // Scan the run's output even for init or first-segment requests, which can observe progress
    // beyond their own requested index.
    while (frontierSegmentExists.test(frontier)) {
      frontier++;
      advanced = true;
    }

    if (advanced) {
      lastProgressAt = now;
      clearTriedTargets();
    }
  }

  /** The running job attempt's output advanced, so it has started and its stall clock restarts. */
  void restartStallClock(TranscodeHandle handle, Instant now) {
    followAttempt(handle, now);
    lastProgressAt = now;
    reportedProgress = true;
  }

  private void followAttempt(TranscodeHandle handle, Instant now) {
    if (!handle.attemptId().equals(trackedAttemptId)) {
      clearTriedTargets();
      trackAttempt(handle, now);
    }
  }

  boolean hasStalled(Duration stallThreshold, Duration startupThreshold, Instant now) {
    return !now.isBefore(stallDeadline(stallThreshold, startupThreshold));
  }

  /** The moment the tracked job attempt counts as stalled unless it publishes again first. */
  Instant stallDeadline(Duration stallThreshold, Duration startupThreshold) {
    // A job attempt that reports progress has started, even before it stores a segment.
    var budget =
        frontier > frontierAtRunStart || reportedProgress ? stallThreshold : startupThreshold;
    return lastProgressAt.plus(budget);
  }

  /** The first media segment of the tracked job attempt. */
  int runStart() {
    return runStart;
  }

  /** The first segment from the tracked job attempt's start that no job attempt has stored. */
  int frontier() {
    return frontier;
  }

  List<ExecutionTargetId> attemptedTargets() {
    return Stream.concat(attemptedSinceProgress.stream(), refusedSinceProgress.stream())
        .distinct()
        .toList();
  }

  Optional<ExecutionTargetId> nextTarget(Set<ExecutionTargetId> liveTargets) {
    return liveTargets.stream()
        .filter(candidate -> !attemptedSinceProgress.contains(candidate))
        .filter(candidate -> !refusedSinceProgress.contains(candidate))
        .findFirst();
  }

  /**
   * A replacement can restart at the last segment with source media, before the first unstored
   * segment. Files stored before dispatch must not count as progress by the replacement.
   */
  void trackReplacement(
      ExecutionTargetId target, TranscodeHandle handle, int firstUnstoredSegment, Instant now) {
    attemptedSinceProgress.add(target);
    trackAttempt(handle, now);
    frontier = Math.max(frontier, firstUnstoredSegment);
    frontierAtRunStart = frontier;
  }

  void markRefused(ExecutionTargetId target) {
    refusedSinceProgress.add(target);
  }

  boolean reopenForUntriedTarget(
      Set<ExecutionTargetId> eligibleNow, TranscodeHandle handle, Instant now) {
    if (nextTarget(eligibleNow).isEmpty()) {
      return false;
    }

    // A refusal can pass, as a full worker's does; only failed workers stay excluded (ADR 0019).
    refusedSinceProgress.clear();
    // Keep the failed attempt's frontier: rescanning from its start would count segments stored
    // before it as progress and give every worker that already failed another try (ADR 0019).
    followAttempt(handle, now);
    lastProgressAt = now;
    return true;
  }

  /**
   * Starts the tracked job attempt's wait for a free job slot by restarting its stall clock, and
   * answers whether that wait still runs.
   */
  boolean waitForJobSlot(Duration stallThreshold, Duration startupThreshold, Instant now) {
    if (!waitsForJobSlot) {
      waitsForJobSlot = true;
      lastProgressAt = now;
      return true;
    }

    return !hasStalled(stallThreshold, startupThreshold, now);
  }

  private void clearTriedTargets() {
    attemptedSinceProgress.clear();
    refusedSinceProgress.clear();
  }

  private void trackAttempt(TranscodeHandle handle, Instant now) {
    trackedAttemptId = handle.attemptId();
    runStart = handle.startSequenceNumber();
    frontier = runStart;
    frontierAtRunStart = runStart;
    lastProgressAt = now;
    reportedProgress = false;
    waitsForJobSlot = false;
  }
}
