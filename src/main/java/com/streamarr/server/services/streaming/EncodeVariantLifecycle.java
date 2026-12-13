package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import java.time.Clock;
import java.time.Duration;

final class EncodeVariantLifecycle extends VariantLifecycle {
  EncodeVariantLifecycle(VariantDispatcher dispatch, Clock clock) {
    super(dispatch, clock);
  }

  @Override
  Duration startupAllowance(MediaSegmentTimeline timeline, int start) {
    // A seek encodes the preceding segment as preroll before it can publish the first segment.
    return start == 0 ? timeline.slotSpan(0, 1) : timeline.slotSpan(start - 1, 2);
  }

  @Override
  SlotShortage.WorkerSlot workerSlot() {
    return SlotShortage.WorkerSlot.JOB;
  }
}
