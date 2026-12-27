package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.ShortCopy;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;

final class EncodeVariantLifecycle extends VariantLifecycle {
  EncodeVariantLifecycle(VariantDispatcher dispatch, Clock clock) {
    super(dispatch, clock);
  }

  @Override
  Duration startupAllowance(MediaSegmentTimeline timeline, int start) {
    // Allow time to decode preceding media when seeking past the first segment.
    return start == 0 ? timeline.slotSpan(0, 1) : timeline.slotSpan(start - 1, 2);
  }

  @Override
  Optional<ShortCopy> shortCopyAfter(VariantMedia media, CompletedJobAttempt completion) {
    return Optional.empty();
  }
}
