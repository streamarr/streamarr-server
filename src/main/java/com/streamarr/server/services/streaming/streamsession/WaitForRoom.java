package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.services.streaming.SegmentRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * How long a variant's start has waited for room since the first worker refused it as full (ADR
 * 0089). No later start or refusal gives it more time. The session mutex guards it.
 */
final class WaitForRoom {
  private Optional<Instant> firstRefusal = Optional.empty();
  private final Set<ExecutionTargetId> asked = new HashSet<>();
  private Optional<UUID> makingRoom = Optional.empty();
  private long newestRequest = Long.MIN_VALUE;
  private boolean exhausted;
  private boolean answered;

  void refused(Instant now) {
    firstRefusal = firstRefusal.or(() -> Optional.of(now));
  }

  /** The start has found room, or another start begins. */
  void startOver() {
    firstRefusal = Optional.empty();
    asked.clear();
    makingRoom = Optional.empty();
    exhausted = false;
    answered = false;
  }

  /** Empty while no worker has refused the start. */
  Optional<Instant> deadline(Duration longestWait) {
    return firstRefusal.map(refusal -> refusal.plus(longestWait));
  }

  /** The first of these workers that this start has not asked to make room yet. */
  Optional<ExecutionTargetId> nextToAsk(List<ExecutionTargetId> workersThatMakeRoom) {
    return workersThatMakeRoom.stream().filter(worker -> !asked.contains(worker)).findFirst();
  }

  void asked(ExecutionTargetId worker) {
    asked.add(worker);
  }

  /** The worker that was asked last has not answered yet, so this job attempt may still wait. */
  void makesRoomFor(UUID jobAttemptId) {
    makingRoom = Optional.of(jobAttemptId);
  }

  boolean isMakingRoomFor(UUID jobAttemptId) {
    return makingRoom.filter(jobAttemptId::equals).isPresent();
  }

  boolean isFirstLookOf(SegmentRequest request) {
    return request.arrival() > newestRequest;
  }

  void looked(SegmentRequest request) {
    newestRequest = Math.max(newestRequest, request.arrival());
  }

  /**
   * The start ended without a job attempt. That answers every request that has looked at the
   * variant, unless the request that ended it could not ask for all the room there is.
   */
  void exhausted(boolean askedForAllRoom) {
    exhausted = true;
    answered = firstRefusal.isPresent() && askedForAllRoom;
  }

  boolean isExhausted() {
    return exhausted;
  }

  boolean isAnswered() {
    return answered;
  }
}
