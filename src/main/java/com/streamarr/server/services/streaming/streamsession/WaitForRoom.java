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
  private Outcome outcome = Outcome.OPEN;

  private enum Outcome {
    /** A worker runs the job attempt, or the start can still find room. */
    OPEN,
    /** The start ended without a job attempt, and the next request may still find room. */
    PARTLY_EXHAUSTED,
    /** No worker has room, which answers every request that has looked at the variant. */
    NO_ROOM
  }

  void refused(Instant now) {
    firstRefusal = firstRefusal.or(() -> Optional.of(now));
  }

  /** The start has found room, or another start begins. */
  void startOver() {
    firstRefusal = Optional.empty();
    asked.clear();
    makingRoom = Optional.empty();
    outcome = Outcome.OPEN;
  }

  boolean hasBegun() {
    return firstRefusal.isPresent();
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
   * The start ended without a job attempt. No worker has room only if one refused the start as full
   * and the request that ended it could ask for all the room there is.
   */
  void exhausted(boolean askedForAllRoom) {
    outcome =
        firstRefusal.isPresent() && askedForAllRoom ? Outcome.NO_ROOM : Outcome.PARTLY_EXHAUSTED;
  }

  boolean isExhausted() {
    return outcome != Outcome.OPEN;
  }

  boolean foundNoRoom() {
    return outcome == Outcome.NO_ROOM;
  }
}
