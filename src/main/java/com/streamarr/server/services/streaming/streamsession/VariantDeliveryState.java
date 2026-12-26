package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntPredicate;
import java.util.function.Predicate;

/** Recovery progress and attempted targets, accessed only under the lifecycle's session mutex. */
final class VariantDeliveryState {
  private UUID trackedAttemptId;
  private int runStart;
  private int frontier;
  private Instant lastProgressAt = Instant.EPOCH;
  private boolean reportedProgress;
  private final Set<ExecutionTargetId> attemptedSinceProgress = new LinkedHashSet<>();
  // The attempted targets that refused the start. No job attempt failed on them.
  private final Set<ExecutionTargetId> refusedSinceProgress = new HashSet<>();
  // The targets eligible at replacement attempts since progress. One that joins later goes first.
  private final Set<ExecutionTargetId> knownSinceProgress = new HashSet<>();
  // The workers that refused the job attempts since the last one that no worker refused as full.
  private final Set<ExecutionTargetId> refusedAsFull = new HashSet<>();
  private UUID refusedAttemptId;
  // Whether the tracked job attempt and the next one count as a try of their worker.
  private boolean trackedStartCounts = true;
  private boolean nextStartCounts = true;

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
      forgetTargets();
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
      forgetTargets();
      trackAttempt(handle, now);
      trackedStartCounts = true;
      nextStartCounts = true;
    }
  }

  private void forgetTargets() {
    attemptedSinceProgress.clear();
    refusedSinceProgress.clear();
    knownSinceProgress.clear();
    retryFullTargets();
  }

  boolean hasStalled(Duration stallThreshold, Duration startupThreshold, Instant now) {
    return !now.isBefore(stallDeadline(stallThreshold, startupThreshold));
  }

  /** The moment the tracked job attempt counts as stalled unless it publishes again first. */
  Instant stallDeadline(Duration stallThreshold, Duration startupThreshold) {
    // Only its own progress shows that a job attempt has started. A stored segment does not: the
    // late upload of an earlier job attempt can have stored it.
    var budget = reportedProgress ? stallThreshold : startupThreshold;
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
    return List.copyOf(attemptedSinceProgress);
  }

  // A newly connected worker goes first, and its arrival gives no failed worker another try (D2).
  Optional<ExecutionTargetId> nextTarget(
      Set<ExecutionTargetId> liveTargets, Set<ExecutionTargetId> skipped) {
    Predicate<ExecutionTargetId> untried =
        candidate -> !attemptedSinceProgress.contains(candidate) && !skipped.contains(candidate);
    return liveTargets.stream()
        .filter(untried.and(candidate -> !knownSinceProgress.contains(candidate)))
        .findFirst()
        .or(() -> liveTargets.stream().filter(untried).findFirst());
  }

  void knowTargets(Set<ExecutionTargetId> eligible) {
    knownSinceProgress.addAll(eligible);
  }

  /**
   * A replacement can restart at the last segment with source media, before the first unstored
   * segment. Files stored before dispatch must not count as progress by the replacement.
   */
  void trackReplacement(
      ExecutionTargetId target, TranscodeHandle handle, int firstUnstoredSegment, Instant now) {
    if (nextStartCounts) {
      attemptedSinceProgress.add(target);
    }

    trackedStartCounts = nextStartCounts;
    nextStartCounts = true;
    trackAttempt(handle, now);
    frontier = Math.max(frontier, firstUnstoredSegment);
  }

  /** Uses the target's try. A start that it refused says nothing about the variant. */
  void markRefused(ExecutionTargetId target) {
    attemptedSinceProgress.add(target);
    refusedSinceProgress.add(target);
  }

  /**
   * Whether the variant failed on every connected target that can run it, asked once {@link
   * #nextTarget} finds none of them untried. A target that left no longer counts, and one that
   * refused the start has not failed it (ADR 0089).
   */
  boolean failedOnEvery(Set<ExecutionTargetId> tried) {
    return !tried.isEmpty() && Collections.disjoint(refusedSinceProgress, tried);
  }

  /**
   * A worker that refused the job attempt as full keeps its try, and recovery skips it until a job
   * attempt runs or fails otherwise, a stop makes room, or the next request starts (ADR 0089).
   */
  void observeRefusal(UUID attemptId, Optional<ExecutionTargetId> refusingWorker) {
    if (refusingWorker.isPresent()) {
      attemptedSinceProgress.remove(refusingWorker.get());
      refusedAsFull.add(refusingWorker.get());
      refusedAttemptId = attemptId;
      nextStartCounts = trackedStartCounts;
      return;
    }

    if (!attemptId.equals(refusedAttemptId)) {
      retryFullTargets();
    }
  }

  /**
   * The wait for room ended before the worker started the job attempt. So the worker keeps its try,
   * as after a refusal, and the next request may ask it again (ADR 0089).
   */
  void observeUnconfirmedStart(ExecutionTargetId worker) {
    attemptedSinceProgress.remove(worker);
    nextStartCounts = trackedStartCounts;
  }

  /**
   * The worker stopped the job attempt to make room, which failed nothing: the worker keeps its try
   * and the job attempt that follows uses none, as the variant's first one does (ADR 0089).
   */
  void observeStopToMakeRoom(ExecutionTargetId stoppingWorker) {
    attemptedSinceProgress.remove(stoppingWorker);
    nextStartCounts = false;
  }

  Set<ExecutionTargetId> fullTargets() {
    return Set.copyOf(refusedAsFull);
  }

  void retryFullTargets() {
    refusedAsFull.clear();
    refusedAttemptId = null;
  }

  boolean reopenForUntriedTarget(
      Set<ExecutionTargetId> eligibleNow, TranscodeHandle handle, Instant now) {
    if (nextTarget(eligibleNow, Set.of()).isEmpty()) {
      return false;
    }

    // Keep the failed attempt's frontier: rescanning from its start would count segments stored
    // before it as progress and give every worker that already failed another try (ADR 0019).
    followAttempt(handle, now);
    lastProgressAt = now;
    retryFullTargets();
    return true;
  }

  private void trackAttempt(TranscodeHandle handle, Instant now) {
    trackedAttemptId = handle.attemptId();
    runStart = handle.startSequenceNumber();
    frontier = runStart;
    lastProgressAt = now;
    reportedProgress = false;
  }
}
