package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSession;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;

@Slf4j
final class CopyVariantLifecycle extends VariantLifecycle {
  // Each outstanding claim's token by job attempt. A different request can observe a claim while
  // the first one holds only a donor mutex.
  private final Map<UUID, UUID> outstanding = new ConcurrentHashMap<>();

  CopyVariantLifecycle(VariantDispatcher dispatch, Clock clock) {
    super(dispatch, clock);
  }

  @Override
  Duration startupAllowance(MediaSegmentTimeline timeline, int start) {
    return timeline.slotSpan(start, 1);
  }

  @Override
  SlotShortage.WorkerSlot workerSlot() {
    return SlotShortage.WorkerSlot.COPY_PLACE;
  }

  @Override
  Optional<Settled> waitForCopyPlace(UUID attempt, RecoveryRequest request, StreamSession session) {
    var reclaim = request.reclaim();
    if (outstanding.containsKey(attempt)) {
      return Optional.of(new Finished(RecoveryResult.WAITING));
    }

    if (!request.makesRoomForCopy(session)) {
      return Optional.empty();
    }

    return jobAttemptControl()
        .refusedCopyStart(session.getRegistration(), attempt)
        .filter(_ -> reclaim.mayAskForRoom())
        .map(refusingWorker -> claimCopyPlace(refusingWorker, attempt));
  }

  private NeedsRoom claimCopyPlace(ExecutionTargetId refusingWorker, UUID attempt) {
    var token = UUID.randomUUID();
    outstanding.put(attempt, token);
    return new NeedsRoom(
        SlotShortage.copyPlaceOn(refusingWorker),
        Optional.of(new CopyClaim(attempt, token, outstanding)));
  }

  @Override
  Optional<ShortCopy> shortCopyAfter(VariantMedia media, CompletedJobAttempt completion) {
    var current = media.current(completion.jobAttemptId());
    if (current.isEmpty()) {
      return Optional.empty();
    }

    var timeline = media.timeline();
    var start = current.get().startSequenceNumber();
    var firstMissing = start;
    while (timeline.advertises(firstMissing) && media.stored(firstMissing)) {
      firstMissing++;
    }

    // The worker fails a job attempt that stores no media segment instead of completing it.
    if (!timeline.advertises(firstMissing) || firstMissing == start) {
      return Optional.empty();
    }

    var session = media.session();
    var probed = ShortCopy.endingWith(firstMissing - 1, timeline, session.getMediaProbe());
    var shortCopy = completion.sourceEndedEarly().map(probed::settledBy).orElse(probed);
    if (!session.tryMarkShortCopy(shortCopy)) {
      return Optional.empty();
    }

    registry().save(session);
    log.info(
        "Copy of session {} ran short after media segment {} of {}: every source stream ended: {}",
        session.getStreamSessionId(),
        shortCopy.lastMediaSegmentIndex(),
        timeline.mediaSegmentCount(),
        shortCopy.everySourceStreamEnded());
    return Optional.of(shortCopy);
  }
}
