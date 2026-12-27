package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.ShortCopy;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;

@Slf4j
final class CopyVariantLifecycle extends VariantLifecycle {
  CopyVariantLifecycle(
      VariantDispatcher dispatch, Clock clock, WaitingSegmentRequests waitingRequests) {
    super(dispatch, clock, waitingRequests);
  }

  @Override
  Duration startupAllowance(MediaSegmentTimeline timeline, int start) {
    return timeline.slotSpan(start, 1);
  }

  @Override
  Optional<ShortCopy> completed(VariantMedia media, CompletedJobAttempt completion) {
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

    log.info(
        "Copy of session {} ran short after media segment {} of {}: every source stream ended: {}",
        session.getStreamSessionId(),
        shortCopy.lastMediaSegmentIndex(),
        timeline.mediaSegmentCount(),
        shortCopy.everySourceStreamEnded());
    return Optional.of(shortCopy);
  }
}
