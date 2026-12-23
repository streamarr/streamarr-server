package com.streamarr.server.fixtures;

import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.streamsession.JobAttemptPauser;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

public final class JobAttemptPauserFixture {

  private JobAttemptPauserFixture() {}

  /** A pauser whose held segment requests no coordinator shares, so none is ever held. */
  public static JobAttemptPauser.JobAttemptPauserBuilder jobAttemptPauserBuilder() {
    var meters = new SimpleMeterRegistry();
    return JobAttemptPauser.builder()
        .heldRequests(new HeldSegmentRequests(meters))
        .meterRegistry(meters);
  }
}
