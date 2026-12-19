package com.streamarr.server.fixtures;

import com.streamarr.server.fakes.FakeTaskScheduler;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.scheduler.SchedulerChecks;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.util.Optional;

public final class SchedulerChecksFixture {

  private SchedulerChecksFixture() {}

  /** Scheduler checks of a server instance without NATS, whose delayed checks never run. */
  public static SchedulerChecks.SchedulerChecksBuilder defaultChecksBuilder() {
    return SchedulerChecks.builder()
        .clock(Clock.systemUTC())
        .taskScheduler(new FakeTaskScheduler())
        .meterRegistry(new SimpleMeterRegistry())
        .serverInstance(new ServerInstance())
        .nats(Optional.empty());
  }
}
