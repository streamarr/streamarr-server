package com.streamarr.server.fixtures;

import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.streamsession.SeekPriority;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

public final class SeekPriorityFixture {

  private SeekPriorityFixture() {}

  /** Seek priority whose held segment requests no coordinator shares, so none is ever held. */
  public static SeekPriority.SeekPriorityBuilder seekPriorityBuilder() {
    var meters = new SimpleMeterRegistry();
    return SeekPriority.builder()
        .heldRequests(new HeldSegmentRequests(meters))
        .meterRegistry(meters);
  }
}
